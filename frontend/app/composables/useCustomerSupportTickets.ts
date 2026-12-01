import { computed, nextTick, onMounted, onScopeDispose, reactive, ref, shallowRef, watch } from 'vue'
import { customerRequestDetails, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useSupportTicketApi } from '~/composables/useSupportTicketApi'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'
import type { CustomerProfile } from '~/types/customer-account'
import type {
  CreateCustomerSupportTicketInput,
  CustomerSupportTicketAttachment,
  CustomerSupportTicketDetail,
  CustomerSupportTicketMessage,
  CustomerSupportTicketSummary,
  SupportServiceType,
  SupportTicketPriority,
  SupportTicketStatus
} from '~/types/support-ticket'
import {
  compareSupportTicketMessages,
  mergeSupportTicketMessages,
  supportTicketAttachmentAccept,
  supportTicketAttachmentError,
  supportTicketSessionScope
} from '~/utils/customer-support-ticket'
import { createSupportTicketRequestKeys } from '~/utils/support-ticket-request-keys'

type TicketFilter = 'ALL' | SupportTicketStatus
type TicketWrite = 'create' | 'reply' | 'close'
type TicketCooldown = 'read' | TicketWrite

interface ReplyDraft {
  content: string
  files: File[]
  error: string
  closeError: string
  action: Exclude<TicketWrite, 'create'> | null
  needsRefresh: boolean
}

const defaultServices: SupportServiceType[] = ['PRE_SALES', 'AFTER_SALES']
const defaultPriorities: SupportTicketPriority[] = ['LOW', 'MEDIUM', 'HIGH']
const filters: TicketFilter[] = ['ALL', 'OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED']

export function useCustomerSupportTickets() {
  const { currentLocale, formatDate, t } = useStorefrontI18n()
  const accountApi = useCustomerAccountApi()
  const ticketApi = useSupportTicketApi()
  const session = useCustomerSession()
  const route = useRoute()
  const router = useRouter()
  const toast = useToast()
  const requestKeys = createSupportTicketRequestKeys()

  let accountRequest = new AbortController()
  let mounted = false
  let listRequest = 0
  let detailRequest = 0
  let selection = 0
  const userId = computed(() => session.isAuthenticated.value ? session.userId.value : null)
  const sessionScope = computed(() => userId.value
    ? `${userId.value}:${supportTicketSessionScope(session.accessToken.value)}`
    : null)
  const profile = ref<CustomerProfile | null>(null)
  const tickets = ref<CustomerSupportTicketSummary[]>([])
  const activeFilter = ref<TicketFilter>('ALL')
  const page = ref(1)
  const totalPages = ref(1)
  const isLoading = ref(true)
  const isRefreshing = ref(false)
  const requestError = ref('')
  let profilePending = false

  const serviceOptions = ref(defaultServices)
  const priorityOptions = ref(defaultPriorities)
  let defaultPriority: SupportTicketPriority = 'LOW'
  let idempotencyTtlSeconds: number | undefined
  let optionsRequest: Promise<void> | undefined
  const reviewRequired = new Map<string, boolean>()
  let formVersion = 0
  const isCreateFormOpen = ref(false)
  const isCreating = ref(false)
  const createError = ref('')
  const createReview = shallowRef<{ key: string, candidates: CustomerSupportTicketSummary[] } | null>(null)
  const ticketForm = reactive({
    serviceType: 'PRE_SALES' as SupportServiceType, priority: 'LOW' as SupportTicketPriority,
    orderNo: '', subject: '', content: ''
  })

  const orderNumbers = ref<string[]>([])
  const verifiedOrderNumbers = new Set<string>()
  const orderSearch = ref('')
  const orderError = ref('')
  const isLoadingOrders = ref(false)
  const isSearchingOrder = ref(false)
  const isVerifyingOrder = ref(false)
  const orderPage = ref(0)
  const orderPageCount = ref(1)
  let orderSearchRequest = 0

  const selectedTicketId = ref<number | null>(null)
  const ticketDetail = ref<CustomerSupportTicketDetail | null>(null)
  const detailPanel = ref<HTMLElement | null>(null)
  const isDetailLoading = ref(false)
  const detailError = ref('')
  const historyError = ref('')
  const attachmentError = ref('')
  const canLoadEarlierMessages = ref(false)
  const isLoadingEarlierMessages = ref(false)
  let messagePage = 1
  let attachmentRequest = new AbortController()
  const downloadingAttachmentIds = reactive(new Set<number>())
  const attachmentUrls = new Map<string, ReturnType<typeof setTimeout>>()

  const replies = new Map<number, ReplyDraft>()
  const selectedReply = shallowRef<ReplyDraft | null>(null)
  const messageFileInput = ref<HTMLInputElement | null>(null)
  const messageDraft = computed({
    get: () => selectedReply.value?.content ?? '',
    set: (content: string) => {
      const draft = selectedReply.value
      if (!draft || draft.action || draft.content === content) return
      draft.content = content
      draft.error = ''
    }
  })
  const messageFiles = computed(() => selectedReply.value?.files ?? [])
  const messageError = computed(() => selectedReply.value?.error ?? '')
  const closeError = computed(() => selectedReply.value?.closeError ?? '')
  const isSendingMessage = computed(() => selectedReply.value?.action === 'reply')
  const isClosingTicket = computed(() => selectedReply.value?.action === 'close')
  const ticketActionsDisabled = computed(() => Boolean(isDetailLoading.value || selectedReply.value?.action || selectedReply.value?.needsRefresh))

  const deadline = reactive<Record<TicketCooldown, number>>({ read: 0, create: 0, reply: 0, close: 0 })
  const now = ref(Date.now())
  let cooldownTimer: ReturnType<typeof setTimeout> | undefined
  const retrySeconds = computed(() => ({
    read: Math.max(0, Math.ceil((deadline.read - now.value) / 1000)),
    create: Math.max(0, Math.ceil((deadline.create - now.value) / 1000)),
    reply: Math.max(0, Math.ceil((deadline.reply - now.value) / 1000)),
    close: Math.max(0, Math.ceil((deadline.close - now.value) / 1000))
  }))

  const statusFilterOptions = computed(() => filters.map(value => ({ value, label: t(`accountSupport.status.${value}`) })))
  const availableOrderOptions = computed(() => {
    const search = orderSearch.value.trim().toLowerCase()
    const matching = orderNumbers.value.filter(number => number.toLowerCase().includes(search))
    return [...new Set([...(ticketForm.orderNo ? [ticketForm.orderNo] : []), ...matching])]
  })
  const hasMoreOrders = computed(() => orderPage.value < orderPageCount.value)
  const pageLabel = computed(() => `${page.value} / ${totalPages.value}`)
  const resultLabel = computed(() => t('accountSupport.results', tickets.value.length))
  const selectedTicketIsClosed = computed(() => ticketDetail.value?.status === 'CLOSED')
  const ticketTimeline = computed(() => {
    const ticket = ticketDetail.value
    if (!ticket) return []
    const opening: CustomerSupportTicketMessage = {
      id: 0, sender_type: 'CUSTOMER', content: ticket.content, attachments: [], created_at: ticket.created_at
    }
    return [opening, ...ticket.messages]
  })

  const serviceTypeLabel = (value: SupportServiceType) => t(`accountSupport.service.${value}`)
  const priorityLabel = (value: SupportTicketPriority) => t(`accountSupport.priority.${value}`)
  const ticketStatusLabel = (value: SupportTicketStatus) => t(`accountSupport.status.${value}`)

  function ticketStatusTone(value: SupportTicketStatus) {
    if (value === 'CLOSED') return 'muted'
    if (value === 'RESOLVED') return 'success'
    if (value === 'IN_PROGRESS') return 'accent'
    return 'warm'
  }

  function formatBytes(size: number) {
    if (size < 1024) return `${size} B`
    if (size < 1024 * 1024) return `${Math.round(size / 1024)} KB`
    return `${new Intl.NumberFormat(currentLocale.value, { maximumFractionDigits: 1 }).format(size / (1024 * 1024))} MB`
  }

  function updateCooldownClock() {
    clearTimeout(cooldownTimer)
    now.value = Date.now()
    const remaining = Math.max(...Object.values(deadline)) - now.value
    if (remaining > 0) cooldownTimer = setTimeout(updateCooldownClock, Math.min(1000, remaining))
  }

  function readError(error: unknown, fallback: string, operation: TicketCooldown = 'read') {
    const details = customerRequestDetails(error, t(`accountSupport.errors.${fallback}`))
    if (details.status === 429) {
      deadline[operation] = Math.max(deadline[operation], Date.now() + (details.retryAfterSeconds ?? 1) * 1000)
      updateCooldownClock()
    }
    return details.message
  }

  function expireSession(status: number) {
    if (status !== 401) return false
    session.clear()
    toast.add({ title: t('request.sessionExpired'), color: 'warning' })
    void session.requireSignIn()
    return true
  }

  function delayActive(operation: TicketCooldown) {
    return Date.now() < deadline[operation]
  }

  function resetTicketForm(orderNo = '') {
    Object.assign(ticketForm, {
      serviceType: orderNo ? 'AFTER_SALES' : serviceOptions.value[0] ?? 'PRE_SALES',
      priority: defaultPriority, orderNo, subject: '', content: ''
    })
    createError.value = ''
    orderSearch.value = ''
    orderError.value = ''
    isVerifyingOrder.value = false
  }

  function loadOptions() {
    if (!userId.value || delayActive('read')) return
    if (optionsRequest) return optionsRequest
    const account = accountRequest
    const version = formVersion
    optionsRequest = ticketApi.getOptions().then(options => {
      if (account.signal.aborted) return
      serviceOptions.value = options.service_types.length ? options.service_types.map(option => option.value) : defaultServices
      priorityOptions.value = options.priorities.length ? options.priorities.map(option => option.value) : defaultPriorities
      defaultPriority = priorityOptions.value.includes(options.default_priority) ? options.default_priority : priorityOptions.value[0] ?? 'LOW'
      const ttl = options.idempotency_ttl_seconds
      idempotencyTtlSeconds = typeof ttl === 'number' && Number.isSafeInteger(ttl) && ttl > 0 ? ttl : undefined
      if (version === formVersion && !isCreating.value) ticketForm.priority = defaultPriority
    }).catch((error: unknown) => {
      if (account.signal.aborted) return
      optionsRequest = undefined
      readError(error, 'partial')
    })
    return optionsRequest
  }

  async function submitWithRequestKey<T>(
    operation: 'create' | 'reply',
    fields: readonly (string | number | null)[],
    files: readonly File[],
    signal: AbortSignal,
    send: (key: string, replayOnly: boolean) => Promise<T>,
    showReviewNotice: () => void,
    refresh: (key: string) => Promise<true | undefined>,
    approveReplacement: (key: string) => boolean | undefined,
    isCurrent = () => !signal.aborted
  ) {
    async function refreshForReview(key: string) {
      reviewRequired.set(key, false)
      showReviewNotice()
      const refreshed = await refresh(key)
      if (isCurrent() && refreshed) reviewRequired.set(key, true)
    }

    await loadOptions()
    if (!isCurrent()) return
    const reservation = await requestKeys.reserve(operation, fields, files, signal, idempotencyTtlSeconds)
    if (!reservation || !isCurrent()) return

    const { key } = reservation
    const mustReview = key !== undefined && (!reservation.submit || reviewRequired.has(key))
    if (mustReview) {
      const approved = reviewRequired.get(key) ? approveReplacement(key) : undefined
      if (approved === undefined) {
        await refreshForReview(key)
        return
      }
      if (!approved) {
        showReviewNotice()
        return
      }
    }
    if (!isCurrent()) return
    const request = mustReview ? reservation.replace() : reservation.submit?.()
    if (!request) return
    if (mustReview) reviewRequired.delete(key)

    try {
      const result = await send(request.key, request.replayOnly)
      request.complete()
      return { result }
    } catch (error: unknown) {
      if (!isCurrent()) return
      const details = customerRequestDetails(error)
      if (details.status === 429) request.allowRateLimitedRetry()
      if (details.error === 'SUPPORT_TICKET_RESULT_UNKNOWN') {
        await refreshForReview(request.key)
        return
      }
      throw error
    }
  }

  async function loadMoreOrders() {
    if (!userId.value || isLoadingOrders.value || !hasMoreOrders.value || delayActive('read')) return
    const account = accountRequest
    const next = orderPage.value + 1
    isLoadingOrders.value = true
    orderError.value = ''
    try {
      const result = await accountApi.getOrders(next, 100)
      if (account.signal.aborted) return
      for (const order of result.list) verifiedOrderNumbers.add(order.order_no)
      orderNumbers.value = [...new Set([...orderNumbers.value, ...result.list.map(order => order.order_no)])]
      orderPage.value = next
      orderPageCount.value = Math.max(1, Number(result.pagination.count) || 1)
    } catch (error: unknown) {
      if (!account.signal.aborted) orderError.value = readError(error, 'orders')
    } finally {
      if (!account.signal.aborted) isLoadingOrders.value = false
    }
  }

  async function lookupOrder(orderNo: string, preselected: boolean) {
    if (!userId.value || !orderNo || delayActive('read')) return
    const account = accountRequest
    const request = ++orderSearchRequest
    const selectedOrder = ticketForm.orderNo
    const current = () => !account.signal.aborted && request === orderSearchRequest && isCreateFormOpen.value && !isCreating.value
      && ticketForm.serviceType === 'AFTER_SALES' && ticketForm.orderNo === selectedOrder
      && (preselected || orderSearch.value.trim() === orderNo)
    if (!preselected) isSearchingOrder.value = true
    else isVerifyingOrder.value = true
    orderError.value = ''
    try {
      const verified = verifiedOrderNumbers.has(orderNo) ? orderNo : (await accountApi.getOrder(orderNo)).order_no
      if (!current()) return
      verifiedOrderNumbers.add(verified)
      if (!orderNumbers.value.includes(verified)) orderNumbers.value = [verified, ...orderNumbers.value]
      ticketForm.orderNo = verified
    } catch (error: unknown) {
      if (current()) orderError.value = readError(error, preselected ? 'preselect' : 'orderSearch')
    } finally {
      if (!account.signal.aborted && request === orderSearchRequest) {
        isSearchingOrder.value = false
        isVerifyingOrder.value = false
      }
    }
  }

  function searchOrder() {
    if (!isSearchingOrder.value && !isCreating.value) return lookupOrder(orderSearch.value.trim(), false)
  }

  function closeCreateForm() {
    if (isCreating.value) return
    isCreateFormOpen.value = false
    ++orderSearchRequest
    isSearchingOrder.value = false
    resetTicketForm()
  }

  function openCreateForm(orderNo = '') {
    if (isCreating.value) return
    ++orderSearchRequest
    isSearchingOrder.value = false
    resetTicketForm(orderNo)
    isCreateFormOpen.value = true
    void loadOptions()
    if (orderNo) void lookupOrder(orderNo, true)
  }

  watch(() => [ticketForm.serviceType, ticketForm.priority, ticketForm.orderNo, ticketForm.subject, ticketForm.content], () => {
    ++formVersion
    createError.value = ''
    createReview.value = null
  }, { flush: 'sync' })

  watch(() => isCreateFormOpen.value && ticketForm.serviceType === 'AFTER_SALES', active => {
    if (active && !orderPage.value) void loadMoreOrders()
  })

  async function loadProfile(id: number) {
    if (profile.value || profilePending) return
    profilePending = true
    const account = accountRequest
    try {
      const result = await accountApi.getProfile(id)
      if (!account.signal.aborted) profile.value = result
    } catch {
      // The conversation list is usable even when account metadata is temporarily unavailable.
    } finally {
      if (!account.signal.aborted) profilePending = false
    }
  }

  async function loadList(notice = '') {
    if (!userId.value || delayActive('read')) return
    const account = accountRequest
    const request = ++listRequest
    const filter = activeFilter.value
    const current = () => !account.signal.aborted && request === listRequest
    isRefreshing.value = true
    requestError.value = notice
    try {
      let requestedPage = page.value
      while (current()) {
        const result = await ticketApi.listTickets({
          page: requestedPage, size: 10, status: filter === 'ALL' ? undefined : filter
        })
        if (!current()) return
        totalPages.value = Math.max(1, Number(result.pagination.count) || 1)
        if (requestedPage <= totalPages.value) {
          page.value = requestedPage
          tickets.value = result.list
          return true as const
        }
        requestedPage = totalPages.value
      }
    } catch (error: unknown) {
      if (current() && !expireSession(customerRequestDetails(error).status)) {
        requestError.value = readError(error, 'load')
      }
    } finally {
      if (current()) {
        isRefreshing.value = false
        isLoading.value = false
      }
    }
  }

  function revokeAttachmentUrl(url: string) {
    clearTimeout(attachmentUrls.get(url))
    attachmentUrls.delete(url)
    URL.revokeObjectURL(url)
  }

  function clearAttachmentDownloads() {
    attachmentRequest.abort()
    attachmentRequest = new AbortController()
    downloadingAttachmentIds.clear()
    for (const url of attachmentUrls.keys()) revokeAttachmentUrl(url)
  }

  function selectTicket(id: number | null) {
    ++selection
    ++detailRequest
    selectedTicketId.value = id
    ticketDetail.value = null
    detailError.value = ''
    historyError.value = ''
    attachmentError.value = ''
    isDetailLoading.value = false
    isLoadingEarlierMessages.value = false
    canLoadEarlierMessages.value = false
    messagePage = 1
    clearAttachmentDownloads()
    if (id !== null && !replies.has(id)) {
      replies.set(id, reactive({ content: '', files: [], error: '', closeError: '', action: null, needsRefresh: false }))
    }
    selectedReply.value = id === null ? null : replies.get(id) ?? null
  }

  function handleTicketReadFailure(id: number, error: unknown) {
    const { status } = customerRequestDetails(error)
    if (expireSession(status)) return true
    if (status !== 403 && status !== 404) return false
    replies.delete(id)
    selectTicket(null)
    tickets.value = tickets.value.filter(ticket => ticket.id !== id)
    void loadList(readError(error, 'unavailable'))
    return true
  }

  function setFilter(filter: TicketFilter) {
    if (filter === activeFilter.value || delayActive('read')) return
    activeFilter.value = filter
    page.value = 1
    totalPages.value = 1
    tickets.value = []
    selectTicket(null)
    return loadList()
  }

  function changePage(nextPage: number) {
    if (nextPage < 1 || nextPage > totalPages.value || nextPage === page.value || delayActive('read')) return
    page.value = nextPage
    tickets.value = []
    selectTicket(null)
    if (import.meta.client) window.scrollTo({ top: 0 })
    return loadList()
  }

  async function loadDetail() {
    const id = selectedTicketId.value
    if (id === null || delayActive('read')) return
    const account = accountRequest
    const request = ++detailRequest
    const current = () => !account.signal.aborted && request === detailRequest
    isDetailLoading.value = true
    isLoadingEarlierMessages.value = false
    detailError.value = ''
    historyError.value = ''
    try {
      const latest = await ticketApi.getTicket(id)
      if (!current()) return
      if (latest.id !== id) throw new Error(t('accountSupport.errors.open'))
      const previous = ticketDetail.value?.messages ?? []
      const latestIds = new Set(latest.messages.map(message => message.id))
      const overlap = previous.some(message => latestIds.has(message.id))
      // Keep a contiguous history. A burst larger than the newest page needs a fresh history walk.
      const messages = mergeSupportTicketMessages(overlap ? previous : [], latest.messages)
      ticketDetail.value = { ...latest, messages }
      messagePage = 1
      const retainedHistory = messages.length > latest.messages.length
      canLoadEarlierMessages.value = retainedHistory
        ? messages.length < latest.message_pagination.total
        : latest.message_pagination.has_more ?? latest.message_pagination.count > 1
      if (selectedReply.value) selectedReply.value.needsRefresh = false
      return true as const
    } catch (error: unknown) {
      if (current() && !handleTicketReadFailure(id, error)) detailError.value = readError(error, 'open')
    } finally {
      if (current()) isDetailLoading.value = false
    }
  }

  async function openTicket(id: number, focusDetail = false) {
    if (selectedTicketId.value === id) {
      selectTicket(null)
      return
    }
    selectTicket(id)
    const opened = selection
    const loading = loadDetail()
    await nextTick()
    if (opened === selection && import.meta.client && (focusDetail || window.matchMedia('(max-width: 760px)').matches)) {
      detailPanel.value?.focus({ preventScroll: true })
      detailPanel.value?.scrollIntoView({ block: 'start' })
    }
    await loading
  }

  async function refreshSupport() {
    if (delayActive('read')) return
    if (userId.value) void loadProfile(userId.value)
    await Promise.all([loadList(), loadDetail()])
  }

  async function loadEarlierMessages() {
    const ticket = ticketDetail.value
    const oldest = ticket?.messages[0]
    if (!ticket || !oldest || !canLoadEarlierMessages.value || isDetailLoading.value || isLoadingEarlierMessages.value || delayActive('read')) return
    const account = accountRequest
    const request = detailRequest
    const current = () => !account.signal.aborted && request === detailRequest && selectedTicketId.value === ticket.id
    isLoadingEarlierMessages.value = true
    historyError.value = ''
    try {
      let next = messagePage + 1
      while (current()) {
        const locator = { page: next, beforeMessageId: oldest.id }
        const earlier = await ticketApi.getTicket(ticket.id, locator)
        if (!current()) return
        if (earlier.id !== ticket.id) throw new Error(t('accountSupport.errors.earlier'))
        const olderMessages = earlier.messages.filter(message => compareSupportTicketMessages(message, oldest) < 0)
        const cursor = earlier.message_pagination.has_more
        const hasMore = cursor ?? next < earlier.message_pagination.count
        if (cursor !== undefined || olderMessages.length || !hasMore) {
          messagePage = next
          canLoadEarlierMessages.value = hasMore && (cursor === undefined || olderMessages.length > 0)
          const currentTicket = ticketDetail.value
          if (currentTicket) {
            ticketDetail.value = { ...currentTicket, messages: mergeSupportTicketMessages(currentTicket.messages, olderMessages) }
          }
          return
        }
        ++next
      }
    } catch (error: unknown) {
      if (current() && !handleTicketReadFailure(ticket.id, error)) historyError.value = readError(error, 'earlier')
    } finally {
      if (current()) isLoadingEarlierMessages.value = false
    }
  }

  async function reviewPreviousCreate(
    key: string,
    input: CreateCustomerSupportTicketInput,
    signal: AbortSignal,
    current: () => boolean
  ) {
    if (delayActive('read')) return
    const candidates = new Map<number, CustomerSupportTicketSummary>()
    try {
      // The visible list may be filtered or on another page. Its ordering is by last update,
      // so even the latest matching submission can be outside the first page.
      let lastPage = 1
      for (let candidatePage = 1; candidatePage <= lastPage; ++candidatePage) {
        const result = await ticketApi.listTickets({ page: candidatePage, size: 100 }, signal)
        if (!current()) return
        lastPage = result.pagination.count
        if (!Number.isSafeInteger(lastPage) || lastPage < 0) throw new Error('Unexpected support ticket pagination')
        for (const ticket of result.list) {
          if (ticket.subject === input.subject && ticket.service_type === input.service_type
            && (ticket.order_no ?? undefined) === input.order_no) {
            candidates.set(ticket.id, ticket)
          }
        }
      }
      createReview.value = { key, candidates: [...candidates.values()] }
      return true as const
    } catch (error: unknown) {
      if (current() && !expireSession(customerRequestDetails(error).status)) {
        createError.value = readError(error, 'load')
      }
    }
  }

  async function createTicket(startNewRequest = false) {
    const customerId = userId.value
    if (!customerId || isCreating.value || isVerifyingOrder.value || delayActive('create')) return
    if (startNewRequest && !createReview.value) return
    const subject = ticketForm.subject.trim()
    const content = ticketForm.content.trim()
    const failure = !subject || !content ? 'required'
      : subject.length > 120 ? 'subjectLength'
      : content.length > 5000 ? 'messageLength'
      : ticketForm.serviceType === 'AFTER_SALES' && !ticketForm.orderNo ? 'orderRequired' : null
    if (failure) {
      createError.value = t(`accountSupport.errors.${failure}`)
      return
    }
    if (ticketForm.serviceType === 'AFTER_SALES' && !verifiedOrderNumbers.has(ticketForm.orderNo)) {
      createError.value = t('accountSupport.errors.orderUnverified')
      return
    }
    const input: CreateCustomerSupportTicketInput = {
      service_type: ticketForm.serviceType, priority: ticketForm.priority,
      order_no: ticketForm.serviceType === 'AFTER_SALES' ? ticketForm.orderNo : undefined, subject, content
    }
    const account = accountRequest
    const version = formVersion
    const current = () => !account.signal.aborted && version === formVersion
    const startingSelection = selection
    isCreating.value = true
    createError.value = ''
    let createdId: number
    try {
      const fields = [customerId, input.service_type, input.priority, input.order_no ?? null, subject, content] as const
      const submission = await submitWithRequestKey(
        'create', fields, [], account.signal,
        (key, replayOnly) => {
          createReview.value = null
          return ticketApi.createTicket(input, key, account.signal, replayOnly)
        },
        () => { createError.value = t('accountSupport.errors.expiredCreate') },
        key => reviewPreviousCreate(key, input, account.signal, current),
        key => createReview.value?.key === key ? startNewRequest : undefined,
        current
      )
      if (!submission || !current()) return
      createdId = submission.result.id
    } catch (error: unknown) {
      if (!account.signal.aborted && !expireSession(customerRequestDetails(error).status)) {
        createError.value = readError(error, 'create', 'create')
      }
      return
    } finally {
      if (!account.signal.aborted) isCreating.value = false
    }
    if (account.signal.aborted) return
    closeCreateForm()
    toast.add({ title: t('accountSupport.toast.requestSent'), color: 'success' })
    await Promise.all([
      loadList(),
      startingSelection === selection ? (selectedTicketId.value === createdId ? loadDetail() : openTicket(createdId)) : undefined
    ])
  }

  function onMessageFilesChange(event: Event) {
    const input = event.target as HTMLInputElement
    const draft = selectedReply.value
    const added = Array.from(input.files ?? [])
    input.value = ''
    if (!draft || ticketActionsDisabled.value || !added.length) return
    const files = [...draft.files, ...added]
    const error = supportTicketAttachmentError(files)
    draft.error = error ? t(`accountSupport.errors.${error}`) : ''
    if (!error) draft.files = files
  }

  function removeMessageFile(index: number) {
    const draft = selectedReply.value
    if (!draft || ticketActionsDisabled.value || !draft.files[index]) return
    draft.files = draft.files.filter((_, fileIndex) => fileIndex !== index)
    draft.error = ''
  }

  async function updateTicket(operation: 'reply' | 'close') {
    const customerId = userId.value
    const ticket = ticketDetail.value
    const draft = selectedReply.value
    if (!customerId || !ticket || !draft || selectedTicketIsClosed.value || ticketActionsDisabled.value || delayActive(operation)) return
    const content = draft.content.trim()
    const files = draft.files
    if (operation === 'reply') {
      const error = supportTicketAttachmentError(files)
        ?? (!content && !files.length ? 'replyRequired' : content.length > 5000 ? 'replyLength' : null)
      if (error) {
        draft.error = t(`accountSupport.errors.${error}`)
        return
      }
      draft.error = ''
    } else {
      if (import.meta.client && !window.confirm(t('accountSupport.closeConfirm'))) return
      draft.closeError = ''
    }
    const account = accountRequest
    const current = () => !account.signal.aborted && replies.get(ticket.id) === draft
    draft.action = operation
    let synchronize = false
    try {
      if (operation === 'reply') {
        const fields = [customerId, ticket.id, content || null] as const
        const submission = await submitWithRequestKey(
          'reply', fields, files, account.signal,
          (key, replayOnly) => ticketApi.sendTicketMessage(ticket.id, content || null, files, key, account.signal, replayOnly),
          () => { draft.error = t('accountSupport.errors.expiredReply') },
          () => selectedTicketId.value === ticket.id ? loadDetail() : Promise.resolve(undefined),
          () => import.meta.client && window.confirm(t('accountSupport.confirmExpiredReply')),
          current
        )
        if (!submission || !current()) return
        draft.content = ''
        draft.files = []
      } else {
        const closed = await ticketApi.closeTicket(ticket.id, account.signal)
        if (!current()) return
        if (closed.id !== ticket.id) throw new Error(t('accountSupport.errors.close'))
        if (ticketDetail.value?.id === ticket.id) {
          ticketDetail.value = { ...ticketDetail.value, status: closed.status, closed_at: closed.closed_at, updated_at: closed.updated_at }
        }
      }
      synchronize = true
      toast.add({ title: t(`accountSupport.toast.${operation === 'reply' ? 'replySent' : 'requestClosed'}`), color: 'success' })
    } catch (error: unknown) {
      if (!current()) return
      const status = customerRequestDetails(error).status
      if (expireSession(status)) return
      synchronize = status === 403 || status === 404 || status === 409
      if (operation === 'reply') draft.error = readError(error, 'reply', 'reply')
      else draft.closeError = readError(error, 'close', 'close')
    } finally {
      if (current()) draft.action = null
    }
    if (synchronize) {
      draft.needsRefresh = true
      const currentTicket = selectedTicketId.value === ticket.id
      if (currentTicket && delayActive('read')) detailError.value = t('accountSupport.errors.sync')
      if (delayActive('read')) requestError.value = t('accountSupport.errors.sync')
      await Promise.all([loadList(), currentTicket ? loadDetail() : undefined])
    }
  }

  async function downloadAttachment(ticketId: number, attachment: CustomerSupportTicketAttachment) {
    if (ticketDetail.value?.id !== ticketId || delayActive('read') || downloadingAttachmentIds.has(attachment.id)) return
    const { signal } = attachmentRequest
    downloadingAttachmentIds.add(attachment.id)
    attachmentError.value = ''
    try {
      const file = await ticketApi.downloadAttachment(ticketId, attachment.id, signal)
      if (signal.aborted) return
      const link = document.createElement('a')
      const url = URL.createObjectURL(file)
      // The browser needs time to start the download before the object URL is revoked.
      attachmentUrls.set(url, setTimeout(() => revokeAttachmentUrl(url), 1000))
      link.hidden = true
      link.href = url
      link.download = attachment.file_name
      try {
        document.body.append(link)
        link.click()
      } finally {
        link.remove()
      }
    } catch (error: unknown) {
      if (signal.aborted) return
      const { status } = customerRequestDetails(error)
      if (expireSession(status)) return
      attachmentError.value = readError(error, 'attachment')
      if (status === 403 || status === 404) await loadDetail()
    } finally {
      if (!signal.aborted) downloadingAttachmentIds.delete(attachment.id)
    }
  }

  function handleCreateQuery() {
    const create = Array.isArray(route.query.create) ? route.query.create[0] : route.query.create
    if (create !== '1' || !userId.value || isCreating.value) return
    const order = Array.isArray(route.query.order_no) ? route.query.order_no[0] : route.query.order_no
    openCreateForm(typeof order === 'string' ? order.trim() : '')
    const query = { ...route.query }
    delete query.create
    delete query.order_no
    void router.replace({ path: route.path, query })
  }

  watch(() => [route.query.create, route.query.order_no], () => {
    if (mounted) handleCreateQuery()
  })

  watch(sessionScope, () => {
    const id = userId.value
    accountRequest.abort()
    accountRequest = new AbortController()
    isCreating.value = false
    closeCreateForm()
    replies.clear()
    selectTicket(null)
    profile.value = null
    profilePending = false
    serviceOptions.value = defaultServices
    priorityOptions.value = defaultPriorities
    defaultPriority = 'LOW'
    optionsRequest = undefined
    idempotencyTtlSeconds = undefined
    reviewRequired.clear()
    verifiedOrderNumbers.clear()
    orderNumbers.value = []
    orderPage.value = 0
    orderPageCount.value = 1
    isLoadingOrders.value = false
    activeFilter.value = 'ALL'
    page.value = 1
    totalPages.value = 1
    tickets.value = []
    requestError.value = ''
    isRefreshing.value = false
    isLoading.value = Boolean(id)
    Object.assign(deadline, { read: 0, create: 0, reply: 0, close: 0 })
    updateCooldownClock()
    if (mounted && id) {
      handleCreateQuery()
      void refreshSupport()
    }
  }, { flush: 'sync' })

  onMounted(async () => {
    mounted = true
    if (!await session.requireSignIn() || !userId.value) {
      isLoading.value = false
      return
    }
    handleCreateQuery()
    if (!isRefreshing.value) await refreshSupport()
  })
  onScopeDispose(() => {
    mounted = false
    accountRequest.abort()
    clearAttachmentDownloads()
    replies.clear()
    clearTimeout(cooldownTimer)
  })

  return {
    t, formatDate, formatBytes, serviceTypeLabel, priorityLabel, ticketStatusLabel, ticketStatusTone,
    profile, tickets, activeFilter, statusFilterOptions, page, totalPages, pageLabel, resultLabel,
    isLoading, isRefreshing, requestError, setFilter, changePage, refreshSupport, retrySeconds,
    ticketForm, serviceOptions, priorityOptions, isCreateFormOpen, isCreating, createError, openCreateForm,
    closeCreateForm, createTicket, createReview, orderSearch, orderError, availableOrderOptions, isLoadingOrders,
    isSearchingOrder, isVerifyingOrder, hasMoreOrders, searchOrder, loadMoreOrders,
    selectedTicketId, ticketDetail, detailPanel, isDetailLoading, detailError, historyError, attachmentError,
    ticketTimeline, selectedTicketIsClosed, openTicket, loadDetail, canLoadEarlierMessages,
    isLoadingEarlierMessages, loadEarlierMessages, messageDraft, messageFiles, messageFileInput, messageError,
    closeError, ticketActionsDisabled, isSendingMessage, isClosingTicket, supportTicketAttachmentAccept,
    downloadAttachment, downloadingAttachmentIds, onMessageFilesChange, removeMessageFile,
    sendMessage: () => updateTicket('reply'),
    closeTicket: () => updateTicket('close')
  }
}
