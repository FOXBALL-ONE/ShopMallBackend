import assert from 'node:assert/strict'
import test from 'node:test'
import { customerSupportTicketPages, setupCustomerSupportTicketPage } from './customer-support-ticket-harness.mjs'

const tick = () => new Promise(resolve => setImmediate(resolve))

function deferred() {
  let resolve, reject
  const promise = new Promise((accept, fail) => { resolve = accept; reject = fail })
  return { promise, resolve, reject }
}

function detail(id, fields = {}) {
  return { id, status: 'OPEN', messages: [], message_pagination: { count: 1, total: 0 }, ...fields }
}

const message = (id, attachments = []) => ({ id, sender_type: 'CUSTOMER', content: `Message ${id}`, attachments })
const listing = (ids, count = 1) => ({ list: ids.map(id => ({ id })), pagination: { count } })
const ids = rows => rows.map(row => row.id).join(',')
const rejected = statusCode => ({ statusCode, data: { transport_failure: statusCode === 500 } })
const attachment = {
  id: 7, file_id: 'a-file', file_name: '雪.txt', content_type: 'text/plain', size_bytes: 5,
  download_url: '/api/support-tickets/11/attachments/7/download',
}

function downloadBrowser() {
  const created = []
  const downloaded = []
  const revoked = []
  const timers = new Map()
  let removed = 0
  const globals = {
    URL: {
      createObjectURL(file) {
        created.push(file)
        return `blob:ticket-test/${created.length}`
      },
      revokeObjectURL: url => revoked.push(url),
    },
    document: {
      body: { append() {} },
      createElement: () => ({
        click() { downloaded.push({ url: this.href, name: this.download }) },
        remove() { ++removed },
      }),
    },
    setTimeout(fn) {
      const timer = Symbol('timer')
      timers.set(timer, fn)
      return timer
    },
    clearTimeout: timer => timers.delete(timer),
  }
  return { globals, created, downloaded, revoked, timers, removed: () => removed }
}

for (const file of customerSupportTicketPages) {
  test(`${file} keeps the latest selection when detail responses arrive out of order`, async t => {
    const first = deferred()
    const second = deferred()
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: { getTicket: id => id === 11 ? first.promise : second.promise },
    })
    t.after(stop)
    await mount()
    const openingFirst = page.openTicket(11)
    const openingSecond = page.openTicket(22)
    second.resolve(detail(22))
    await openingSecond
    first.resolve(detail(11))
    await openingFirst
    await tick()
    assert.equal(page.selectedTicketId.value, 22)
    assert.equal(page.ticketDetail.value?.id, 22)
  })

  test(`${file} retries in place and switches focus on narrow screens`, async t => {
    const actions = []
    let reads = 0
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      window: { matchMedia: () => ({ matches: true }) },
      ticketApi: {
        getTicket: async id => {
          if (++reads === 1) throw rejected(500)
          return detail(id, { status: reads > 2 ? 'CLOSED' : 'OPEN' })
        },
      },
    })
    t.after(stop)
    await mount()
    page.detailPanel.value = { focus: () => actions.push('focus'), scrollIntoView: () => actions.push('scroll') }
    await page.openTicket(11)
    assert.deepEqual(actions, ['focus', 'scroll'])
    assert.ok(page.detailError.value)
    await page.loadDetail()
    assert.equal(page.selectedTicketId.value, 11)
    assert.equal(page.ticketDetail.value.status, 'OPEN')
    page.messageDraft.value = 'Keep the draft'
    await page.refreshSupport()
    assert.equal(page.ticketDetail.value.status, 'CLOSED')
    assert.equal(page.messageDraft.value, 'Keep the draft')
  })

  test(`${file} discards stale history and follows the next anchor without changing current status`, async t => {
    const stale = deferred()
    const locators = []
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: {
        getTicket: async (id, locator) => {
          if (locator) locators.push({ id, ...locator })
          if (id === 11 && locator) return stale.promise
          if (!locator) return detail(id, {
            status: 'RESOLVED',
            messages: [message(4), message(5)],
            message_pagination: { count: 3, total: 5, has_more: true },
          })
          return detail(id, {
            status: 'OPEN',
            messages: locator.beforeMessageId === 4 ? [message(3), message(4)] : [message(1), message(2)],
            message_pagination: { count: 3, total: 5, has_more: locator.beforeMessageId === 4 },
          })
        },
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(11)
    const history = page.loadEarlierMessages()
    await page.openTicket(22)
    await page.loadEarlierMessages()
    stale.resolve(detail(11, { messages: [message(2)] }))
    await history
    assert.equal(page.isLoadingEarlierMessages.value, false)
    assert.equal(page.ticketDetail.value.id, 22)
    assert.equal(page.ticketDetail.value.status, 'RESOLVED')
    assert.equal(ids(page.ticketDetail.value.messages), '3,4,5')
    await page.loadEarlierMessages()
    assert.equal(ids(page.ticketDetail.value.messages), '1,2,3,4,5')
    assert.equal(page.canLoadEarlierMessages.value, false)
    assert.deepEqual(locators, [
      { id: 11, page: 2, beforeMessageId: 4 },
      { id: 22, page: 2, beforeMessageId: 4 },
      { id: 22, page: 3, beforeMessageId: 3 },
    ])
  })

  test(`${file} walks legacy pages when new replies shift the loaded history`, async t => {
    const pages = []
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: {
        getTicket: async (id, locator) => {
          const pageNumber = locator?.page ?? 1
          pages.push(pageNumber)
          const rows = pageNumber === 1 ? [4, 5] : pageNumber === 2 ? [4, 5] : pageNumber === 3 ? [2, 3] : [1]
          return detail(id, { messages: rows.map(id => message(id)), message_pagination: { count: 4, total: 7 } })
        },
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(11)
    await page.loadEarlierMessages()
    await page.loadEarlierMessages()
    assert.equal(ids(page.ticketDetail.value.messages), '1,2,3,4,5')
    assert.equal(page.canLoadEarlierMessages.value, false)
    assert.deepEqual(pages, [1, 2, 3, 4])
  })

  test(`${file} applies the latest filter and current page after a close`, async t => {
    const stale = deferred()
    const closing = deferred()
    const requests = []
    let closed = false
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: {
        listTickets: async query => {
          requests.push({ ...query })
          if (query.status === 'CLOSED') return stale.promise
          if (query.status === 'OPEN') return closed ? (query.page === 1 ? listing([33]) : listing([])) : listing([11], 2)
          return listing([11])
        },
        getTicket: async id => detail(id, { status: closed ? 'CLOSED' : 'OPEN' }),
        closeTicket: () => closing.promise,
      },
    })
    t.after(stop)
    await mount()
    const filter = page.setFilter('CLOSED')
    await page.setFilter('OPEN')
    stale.resolve(listing([99]))
    await filter
    assert.equal(ids(page.tickets.value), '11')
    await page.changePage(2)
    await page.openTicket(11)
    const close = page.closeTicket()
    closed = true
    closing.resolve({ id: 11, status: 'CLOSED' })
    await close
    assert.equal(page.selectedTicketId.value, 11)
    assert.equal(page.ticketDetail.value.status, 'CLOSED')
    assert.equal(page.page.value, 1)
    assert.equal(ids(page.tickets.value), '33')
    assert.deepEqual(requests.slice(-2).map(({ page, status }) => ({ page, status })), [{ page: 2, status: 'OPEN' }, { page: 1, status: 'OPEN' }])
  })

  test(`${file} binds close and reply completions to the original ticket`, async t => {
    const reply = deferred()
    const close = deferred()
    let replied = false
    let ticket22Closed = false
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: {
        listTickets: async () => listing(replied ? [11, 22, 33] : [22, 11, 33]),
        getTicket: async id => detail(id, {
          status: id === 11 && replied ? 'IN_PROGRESS' : id === 22 && ticket22Closed ? 'CLOSED' : 'OPEN',
          messages: id === 11 && replied ? [message(101)] : [],
        }),
        sendTicketMessage: () => reply.promise,
        closeTicket: () => close.promise,
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(11)
    page.messageDraft.value = 'Reply for 11'
    const sending = page.sendMessage()
    await page.openTicket(22)
    const closing = page.closeTicket()
    await page.openTicket(33)
    page.messageDraft.value = 'Draft for 33'
    replied = true
    ticket22Closed = true
    close.resolve({ id: 22, status: 'CLOSED' })
    reply.resolve(message(101))
    await Promise.all([sending, closing])
    assert.equal(page.ticketDetail.value.id, 33)
    assert.equal(page.ticketDetail.value.status, 'OPEN')
    assert.equal(page.messageDraft.value, 'Draft for 33')
    assert.equal(ids(page.tickets.value), '11,22,33')
    await page.openTicket(11)
    assert.equal(page.ticketDetail.value.status, 'IN_PROGRESS')
    assert.equal(ids(page.ticketDetail.value.messages), '101')
    assert.equal(page.messageDraft.value, '')
  })

  test(`${file} reuses create and reply keys across unknown results and honors Retry-After`, async t => {
    let clock = 100000
    class TestDate extends Date { static now() { return clock } }
    const createKeys = []
    const replyKeys = []
    const { page, userId, mount, stop } = setupCustomerSupportTicketPage(file, {
      globals: { Date: TestDate },
      ticketApi: {
        getTicket: async id => detail(id),
        createTicket: async (_input, key) => {
          createKeys.push(key)
          if (createKeys.length === 1) throw { statusCode: 429, data: { retry_after: 5 } }
          throw rejected(500)
        },
        sendTicketMessage: async (_id, _content, _files, key) => {
          replyKeys.push(key)
          if (replyKeys.length === 1) throw { statusCode: 429, data: { retry_after: 3 } }
          throw rejected(500)
        },
      },
    })
    t.after(stop)
    await mount()
    page.openCreateForm()
    page.ticketForm.subject = 'Question'
    page.ticketForm.content = 'Unsaved request'
    await page.createTicket()
    assert.equal(page.retrySeconds.value.create, 5)
    await page.createTicket()
    assert.equal(createKeys.length, 1)
    assert.equal(page.ticketForm.content, 'Unsaved request')
    clock += 5000
    await page.createTicket()
    assert.equal(createKeys[0], createKeys[1])
    page.ticketForm.content = 'Updated'
    page.ticketForm.content = 'Unsaved request'
    await page.createTicket()
    assert.notEqual(createKeys[1], createKeys[2])
    await page.openTicket(11)
    page.messageDraft.value = 'Reply'
    await page.sendMessage()
    assert.equal(page.retrySeconds.value.reply, 3)
    await page.sendMessage()
    assert.equal(replyKeys.length, 1)
    await page.openTicket(22)
    await page.openTicket(11)
    clock += 3000
    await page.sendMessage()
    assert.equal(replyKeys[0], replyKeys[1])
    userId.value = 8
    await tick()
    await page.openTicket(11)
    assert.equal(page.messageDraft.value, '')
    page.messageDraft.value = 'Reply'
    await page.sendMessage()
    assert.notEqual(replyKeys[1], replyKeys[2])
    page.openCreateForm()
    page.ticketForm.subject = 'Question'
    page.ticketForm.content = 'Unsaved request'
    await page.createTicket()
    assert.notEqual(createKeys[2], createKeys[3])
  })

  test(`${file} loads and searches orders beyond the first 100 and preserves the preselection`, async t => {
    const orderPages = []
    const lookups = []
    let options = 0
    let orderNo
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      query: { create: '1', order_no: 'ORDER-155' },
      accountApi: {
        getOrders: async (page, size) => {
          orderPages.push([page, size])
          return {
            list: Array.from({ length: page === 1 ? 100 : 10 }, (_, index) => ({ order_no: `ORDER-${(page - 1) * 100 + index + 1}` })),
            pagination: { count: 3 },
          }
        },
        getOrder: async number => {
          lookups.push(number)
          return { order_no: number }
        },
      },
      ticketApi: {
        getOptions: async () => {
          ++options
          return { service_types: [], priorities: [], default_priority: 'MEDIUM' }
        },
        getTicket: async id => detail(id),
        createTicket: async input => {
          orderNo = input.order_no
          return { id: 22 }
        },
      },
    })
    t.after(stop)
    await mount()
    await tick()
    assert.equal(page.ticketForm.orderNo, 'ORDER-155')
    assert.equal(page.ticketForm.priority, 'MEDIUM')
    await page.refreshSupport()
    await page.setFilter('OPEN')
    assert.deepEqual(orderPages, [[1, 100]])
    assert.equal(options, 1)
    page.orderSearch.value = '109'
    await page.loadMoreOrders()
    assert.deepEqual([...page.availableOrderOptions.value], ['ORDER-155', 'ORDER-109'])
    page.orderSearch.value = 'ORDER-267'
    await page.searchOrder()
    assert.equal(page.ticketForm.orderNo, 'ORDER-267')
    assert.deepEqual(lookups, ['ORDER-155', 'ORDER-267'])
    page.ticketForm.subject = 'Order support'
    page.ticketForm.content = 'Details'
    await page.createTicket()
    assert.equal(orderNo, 'ORDER-267')
  })

  test(`${file} validates attachment types and downloads older files from a closed ticket`, async t => {
    const browser = downloadBrowser()
    const locators = []
    const download = deferred()
    const requests = []
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      globals: browser.globals,
      ticketApi: {
        getTicket: async (id, locator) => {
          if (!locator) return detail(id, { status: 'CLOSED', messages: [message(4)], message_pagination: { count: 2, total: 2, has_more: true } })
          locators.push({ ...locator })
          return detail(id, {
            status: 'OPEN',
            messages: [{ ...message(3, [attachment]), sender_type: 'ADMIN' }],
            message_pagination: { count: 2, total: 2, has_more: false },
          })
        },
        downloadAttachment: (ticketId, attachmentId) => {
          requests.push([ticketId, attachmentId])
          return download.promise
        },
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(11)
    await page.loadEarlierMessages()
    const choose = (...files) => page.onMessageFilesChange({ target: { files, value: 'picked' } })
    choose(new File(['data'], 'receipt.pdf', { type: 'image/png' }))
    assert.equal(page.messageError.value, 'accountSupport.errors.fileType')
    assert.equal(page.messageFiles.value.length, 0)
    choose(new File([], 'empty.txt', { type: 'text/plain' }))
    assert.equal(page.messageError.value, 'accountSupport.errors.fileEmpty')
    choose(new File(['receipt'], 'receipt.TXT', { type: 'text/plain' }))
    assert.equal(page.messageFiles.value.length, 1)

    const first = page.downloadAttachment(11, attachment)
    assert.equal(page.downloadingAttachmentIds.has(7), true)
    await page.downloadAttachment(11, attachment)
    assert.deepEqual(requests, [[11, 7]])
    const bytes = new Blob([Uint8Array.of(0xef, 0xbb, 0xbf, 0xff, 0x0a)], { type: 'text/plain' })
    download.resolve(bytes)
    await first
    assert.equal(page.downloadingAttachmentIds.has(7), false)
    assert.equal(ids(page.ticketDetail.value.messages), '3,4')
    assert.equal(page.ticketDetail.value.status, 'CLOSED')
    assert.equal(page.ticketDetail.value.messages[0].sender_type, 'ADMIN')
    assert.deepEqual(locators, [{ page: 2, beforeMessageId: 4 }])
    assert.deepEqual(browser.created, [bytes])
    assert.deepEqual(browser.downloaded, [{ url: 'blob:ticket-test/1', name: '雪.txt' }])
    assert.equal(browser.removed(), 1)
    assert.deepEqual(browser.revoked, [])

    for (const timer of browser.timers.values()) timer()
    assert.deepEqual(browser.revoked, ['blob:ticket-test/1'])
    await page.downloadAttachment(11, attachment)
    assert.deepEqual(requests, [[11, 7], [11, 7]])
    stop()
    assert.deepEqual(browser.revoked, ['blob:ticket-test/1', 'blob:ticket-test/2'])
    assert.equal(browser.timers.size, 0)
  })

  test(`${file} keeps draft files on conflict and clears an inaccessible ticket`, async t => {
    const statuses = new Map([[11, 'RESOLVED'], [22, 'OPEN']])
    const replyAttempts = []
    let listReads = 0
    const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
      ticketApi: {
        listTickets: async () => { ++listReads; return listing([...statuses.keys()]) },
        getTicket: async id => {
          if (!statuses.has(id)) throw rejected(403)
          return detail(id, { status: statuses.get(id), messages: [message(101)] })
        },
        sendTicketMessage: async (_id, content, files, key) => {
          replyAttempts.push({ content, file: files[0], key })
          statuses.set(11, 'OPEN')
          throw rejected(409)
        },
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(22)
    page.messageDraft.value = 'Keep this other draft'
    await page.openTicket(11)
    const receipt = new File(['proof'], 'receipt.txt', { type: 'text/plain' })
    page.onMessageFilesChange({ target: { files: [receipt], value: 'picked' } })
    page.messageDraft.value = 'Follow-up'
    await page.sendMessage()
    assert.equal(listReads, 2)
    assert.equal(page.ticketDetail.value.status, 'OPEN')
    assert.equal(page.messageDraft.value, 'Follow-up')
    assert.equal(page.messageFiles.value[0], receipt)
    assert.deepEqual(replyAttempts.map(({ content, file }) => ({ content, file })), [{ content: 'Follow-up', file: receipt }])
    assert.equal(page.messageError.value, 'accountSupport.errors.reply')
    statuses.delete(11)
    await page.loadDetail()
    await tick()
    assert.equal(page.ticketDetail.value, null)
    assert.equal(page.selectedTicketId.value, null)
    assert.equal(page.requestError.value, 'accountSupport.errors.unavailable')
    assert.equal(ids(page.tickets.value), '22')
    assert.equal(listReads, 3)
    await page.openTicket(22)
    assert.equal(page.messageDraft.value, 'Keep this other draft')
    statuses.set(11, 'OPEN')
    await page.openTicket(11)
    assert.equal(page.messageDraft.value, '')
    assert.equal(page.messageFiles.value.length, 0)
  })

  test(`${file} clears session drafts and cancels stale attachment downloads`, async t => {
    const token = (role, version, jti) => `a.${Buffer.from(JSON.stringify({ role, auth_version: version, jti })).toString('base64url')}.b`
    const browser = downloadBrowser()
    const pending = deferred()
    const signals = []
    const requests = []
    const { page, accessToken, mount, stop } = setupCustomerSupportTicketPage(file, {
      accessToken: token('CUSTOMER', 1, 'original'),
      globals: browser.globals,
      accountApi: {
        getOrder: async orderNo => {
          requests.push(orderNo)
          if (requests.length > 1) throw rejected(404)
          return { order_no: orderNo }
        },
      },
      ticketApi: {
        getTicket: async id => detail(id, { messages: [message(3, [attachment])] }),
        downloadAttachment: (_ticketId, _attachmentId, signal) => {
          signals.push(signal)
          return signals.length === 1 ? Promise.resolve(new Blob(['12345'])) : pending.promise
        },
      },
    })
    t.after(stop)
    await mount()
    page.openCreateForm('OWNER-ORDER')
    await tick()
    page.ticketForm.subject = 'Draft subject'
    await page.openTicket(11)
    page.messageDraft.value = 'Existing reply'
    await page.downloadAttachment(11, attachment)
    const lateDownload = page.downloadAttachment(11, attachment)

    accessToken.value = token('CUSTOMER', 1, 'rotated')
    assert.equal(page.messageDraft.value, 'Existing reply')
    assert.equal(page.ticketForm.subject, 'Draft subject')
    assert.equal(signals[1].aborted, false)

    accessToken.value = token('SUPPORT', 1, 'role-changed')
    assert.equal(signals[1].aborted, true)
    assert.deepEqual(browser.revoked, ['blob:ticket-test/1'])
    assert.equal(page.isCreateFormOpen.value, false)
    assert.equal(page.ticketForm.subject, '')
    assert.equal(page.selectedTicketId.value, null)
    assert.equal(page.ticketDetail.value, null)
    assert.equal(page.downloadingAttachmentIds.size, 0)
    pending.resolve(new Blob(['late']))
    await lateDownload
    assert.equal(browser.downloaded.length, 1)

    accessToken.value = token('CUSTOMER', 3, 'signed-in-again')
    await page.openTicket(11)
    assert.equal(page.messageDraft.value, '')
    page.openCreateForm('OWNER-ORDER')
    await tick()
    assert.deepEqual(requests, ['OWNER-ORDER', 'OWNER-ORDER'])

    page.messageDraft.value = 'New session reply'
    accessToken.value = token('CUSTOMER', 4, 'authorization-changed')
    assert.equal(page.selectedTicketId.value, null)
    assert.equal(page.messageDraft.value, '')
  })

  test(`${file} surfaces attachment failures and expires an unauthorized session`, async t => {
    const browser = downloadBrowser()
    let reads = 0
    let status = 404
    let signIns = 0
    const { page, accessToken, mount, stop } = setupCustomerSupportTicketPage(file, {
      globals: browser.globals,
      requireSignIn: async () => ++signIns,
      ticketApi: {
        getTicket: async id => {
          ++reads
          return detail(id, { messages: [message(3, [attachment])] })
        },
        downloadAttachment: async () => { throw rejected(status) },
      },
    })
    t.after(stop)
    await mount()
    await page.openTicket(11)
    page.messageDraft.value = 'Existing reply'
    await page.downloadAttachment(11, attachment)
    assert.equal(page.attachmentError.value, 'accountSupport.errors.attachment')
    assert.equal(reads, 2)
    assert.equal(page.messageDraft.value, 'Existing reply')
    assert.equal(browser.created.length, 0)

    status = 401
    await page.downloadAttachment(11, attachment)
    assert.equal(accessToken.value, null)
    assert.equal(signIns, 2)
    assert.equal(page.selectedTicketId.value, null)
    assert.equal(page.ticketDetail.value, null)
    assert.equal(page.messageDraft.value, '')
  })
}

test('ticket requests pass form bodies, stable keys and pagination to shared HTTP', t => {
  const requests = []
  const { load, stop } = setupCustomerSupportTicketPage('pages/account/support-tickets.vue', {
    globals: {
      useHttp: () => ({
        post: (...args) => requests.push(args),
        get: (...args) => requests.push(args),
      }),
    },
  })
  t.after(stop)
  const api = load('composables/useSupportTicketApi.ts').useSupportTicketApi()
  const signal = new AbortController().signal
  api.createTicket({ service_type: 'PRE_SALES', priority: 'LOW', subject: 'A+B', content: '你好 & спасибо' }, 'same-create-key', signal)
  const [createPath, body, options] = requests[0]
  assert.equal(createPath, '/support-tickets')
  assert.equal(options.payloadMode, 'json')
  assert.match(options.headers['Content-Type'], /^application\/x-www-form-urlencoded/)
  assert.equal(options.headers['Idempotency-Key'], 'same-create-key')
  assert.equal(options.retry, 0)
  assert.equal(body.get('content'), '你好 & спасибо')
  assert.equal(body.has('order_no'), false)
  assert.match(body.toString(), /subject=A%2BB/)
  api.sendTicketMessage(9, 'A&B', [new File(['bytes'], 'receipt.txt', { type: 'text/plain' })], 'same-reply-key', signal)
  const [replyPath, form, replyOptions] = requests[1]
  assert.equal(replyPath, '/support-tickets/9/messages')
  assert.equal(form.get('content'), 'A&B')
  assert.equal(form.get('files').name, 'receipt.txt')
  assert.equal(replyOptions.headers['Idempotency-Key'], 'same-reply-key')
  assert.equal(replyOptions.headers['Content-Type'], undefined)
  api.getTicket(9, { page: 2, beforeMessageId: 16 })
  assert.deepEqual({ ...requests[2][1] }, { message_page: 2, message_size: 50, before_message_id: 16 })
})

test('ticket download uses the customer HTTP client to refresh authorization and preserve exact bytes', async t => {
  const requests = []
  const oldToken = { value: 'old-access' }
  const payload = Uint8Array.of(0xef, 0xbb, 0xbf, 0xff, 0x0a)
  let http
  const { load, stop } = setupCustomerSupportTicketPage(customerSupportTicketPages[0], {
    globals: {
      useHttp: () => http,
      useCookie: () => oldToken,
      useRuntimeConfig: () => ({ public: { apiBase: 'https://store.example/api' } }),
      watch() {},
      Headers,
      createError: options => Object.assign(new Error(options.statusMessage), options),
    },
    fetch: async (url, options) => {
      const auth = options.headers.get('Authorization')
      requests.push({ url, auth, cache: options.cache, redirect: options.redirect })
      if (url.endsWith('/auth/refresh')) return Response.json({ status: 200, data: { access_token: 'renewed-access' } })
      if (auth === 'Bearer old-access') {
        return Response.json({ status: 401, data: { error: 'ACCESS_TOKEN_EXPIRED' } }, { status: 401 })
      }
      if (url.endsWith('/15/download')) return new Response('Not found', { status: 404 })
      return new Response(payload, { headers: { 'Content-Type': 'text/plain' } })
    },
  })
  t.after(stop)
  http = load('composables/useHttp.ts').useHttp()
  const api = load('composables/useSupportTicketApi.ts').useSupportTicketApi()
  const signal = new AbortController().signal
  const file = await api.downloadAttachment(11, 7, signal)
  assert.equal(file.type, 'text/plain')
  assert.deepEqual(new Uint8Array(await file.arrayBuffer()), payload)
  assert.deepEqual(requests, [
    { url: `https://store.example${attachment.download_url}`, auth: 'Bearer old-access', cache: 'no-store', redirect: 'error' },
    { url: 'https://store.example/api/auth/refresh', auth: null, cache: undefined, redirect: undefined },
    { url: `https://store.example${attachment.download_url}`, auth: 'Bearer renewed-access', cache: 'no-store', redirect: 'error' },
  ])
  await assert.rejects(api.downloadAttachment(11, 15, signal), { statusCode: 404 })
})
