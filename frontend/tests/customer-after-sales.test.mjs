import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import { customerSupportTicketPages, setupCustomerSupportTicketPage } from './customer-support-ticket-harness.mjs'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')

function readProjectFile(path) {
  return readFileSync(new URL(`../${path}`, import.meta.url), 'utf8')
}

function assertCompilesAsVuePage(path) {
  const source = readProjectFile(path)
  const { descriptor, errors } = parse(source, { filename: path })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: path })
  const template = compileTemplate({
    filename: path,
    source: descriptor.template.content,
    id: path,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })
  assert.deepEqual(template.errors, [])
  return source
}

test('purchase page compiles and shows return terms before add-to-cart', () => {
  const source = assertCompilesAsVuePage('app/pages/product/[id].vue')
  const disclosurePosition = source.indexOf('class="product-return-policy"')
  const purchasePosition = source.indexOf('class="product-add-button"')

  assert.ok(disclosurePosition >= 0)
  assert.ok(purchasePosition > disclosurePosition)
  assert.match(source, /to="\/shipping-returns"/)
  assert.match(source, /productDetail\.returnConditions/)
  assert.match(source, /productDetail\.returnIssues/)
})

test('order detail keeps its after-sales link tied to the current order', () => {
  const source = assertCompilesAsVuePage('app/pages/orders/[orderNo]/index.vue')
  const link = assertCompilesAsVuePage('app/components/CustomerOrderSupportLink.vue')

  assert.match(source, /class="order-after-sales"/)
  assert.match(source, /orderDetail\.afterSales\.(?:request|conditions|issues)/)
  assert.match(source, /<CustomerOrderSupportLink :order-no="order\.order_no">/)
  assert.match(source, /to="\/shipping-returns"/)
  assert.match(link, /path: '\/account\/support-tickets', query: \{ create: '1', order_no: orderNo \}/)
})

test('after-sales support still requires a customer-owned order selection', async t => {
  const service = readProjectFile('../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt')
  assert.match(service, /findByOrderNoAndCustomerId\(it, customerId\)/)
  assert.match(service, /只能关联自己的订单/)

  for (const file of customerSupportTicketPages) {
    await t.test(file, async t => {
      const lookups = []
      const submissions = []
      const { page, mount, stop } = setupCustomerSupportTicketPage(file, {
        query: { create: '1', order_no: '  OTHER-CUSTOMER-ORDER  ' },
        accountApi: {
          getOrder: async orderNo => {
            lookups.push(orderNo)
            if (orderNo !== 'OWNED-ORDER') throw { statusCode: 404 }
            return { order_no: orderNo }
          },
        },
        ticketApi: {
          createTicket: async input => {
            submissions.push({ ...input })
            return { id: 17 }
          },
          getTicket: async id => ({ id, status: 'OPEN', messages: [], message_pagination: { count: 1, total: 0 } }),
        },
      })
      t.after(stop)
      await mount()

      assert.equal(page.ticketForm.serviceType, 'AFTER_SALES')
      assert.equal(page.ticketForm.orderNo, 'OTHER-CUSTOMER-ORDER')
      assert.ok(page.availableOrderOptions.value.includes('OTHER-CUSTOMER-ORDER'))
      page.ticketForm.subject = 'Order support'
      page.ticketForm.content = 'Order details'
      await page.createTicket()
      assert.equal(submissions.length, 0)
      assert.equal(page.createError.value, 'accountSupport.errors.orderUnverified')

      page.ticketForm.orderNo = ''
      await page.createTicket()
      assert.equal(submissions.length, 0)
      assert.equal(page.createError.value, 'accountSupport.errors.orderRequired')

      page.orderSearch.value = 'OWNED-ORDER'
      await page.searchOrder()
      assert.deepEqual(lookups, ['OTHER-CUSTOMER-ORDER', 'OWNED-ORDER'])
      assert.equal(page.ticketForm.orderNo, 'OWNED-ORDER')
      await page.createTicket()
      assert.deepEqual(submissions, [{
        service_type: 'AFTER_SALES', priority: 'LOW', order_no: 'OWNED-ORDER',
        subject: 'Order support', content: 'Order details',
      }])
      assert.equal(page.selectedTicketId.value, 17)
      assert.equal(page.ticketDetail.value.id, 17)
    })
  }
})

test('all storefront languages disclose the return window and item-condition terms', () => {
  const catalogMessages = readProjectFile('app/i18n/catalog-detail.ts')
  const locales = ['en-US', 'zh-CN', 'ru-RU'].map(locale => readProjectFile(`i18n/locales/${locale}/account.ts`))
  const allCopy = [catalogMessages, ...locales].join('\n')

  assert.match(allCopy, /30 days/)
  assert.match(allCopy, /30 天/)
  assert.match(allCopy, /30 дней/)
  assert.match(allCopy, /unworn/)
  assert.match(allCopy, /未穿着/)
  assert.match(allCopy, /неношеными/)
  assert.match(allCopy, /Final.sale/i)
  assert.match(allCopy, /最终销售/)
  assert.match(allCopy, /Final Sale/)
  assert.match(allCopy, /damaged, defective/)
  assert.match(allCopy, /破损、有瑕疵/)
  assert.match(allCopy, /повреждённый, бракованный/)
})
