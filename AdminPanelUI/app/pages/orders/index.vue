<script setup lang="ts">
import { RefreshCw } from '@lucide/vue'
import { computed, h, onMounted, reactive, ref, watch } from 'vue'
import type { DataTableColumns, FormInst, FormRules, TagProps } from 'naive-ui'
import { NButton, NTag, useMessage } from 'naive-ui'
import { ORDER_STATUS_OPTIONS } from '~/composables/useOrderApi'
import type {
  AlipayUnpaidChannelResult,
  OrderCollectionStatus,
  OrderDetail,
  OrderListItem,
  OrderListQuery,
  OrderPaymentStatusResponse,
  OrderRefundStatusResponse,
  OrderStatus,
} from '~/types/order'

definePageMeta({ layout: 'default' })

const api = useOrderApi()
const route = useRoute()
const { confirmDeleteRequest } = useDeleteConfirmation()
const message = useMessage()
const loading = ref(false)
const orders = ref<OrderListItem[]>([])
const selectedOrder = ref<OrderListItem | null>(null)
const selectedOrderDetail = ref<OrderDetail | null>(null)
const paymentStatus = ref<OrderPaymentStatusResponse | null>(null)
const refundStatus = ref<OrderRefundStatusResponse | null>(null)
const detailLoading = ref(false)
const paymentStatusLoading = ref(false)
let detailRequestVersion = 0
let paymentRequestVersion = 0
let refundRequestVersion = 0
let orderListRequestVersion = 0
const refundStatusLoading = ref(false)
const detailOpen = ref(false)
const refundOpen = ref(false)
const refundLoading = ref(false)
const deletingOrderNo = ref<string | null>(null)
const refundFormRef = ref<FormInst | null>(null)
const alipayUnpaidOpen = ref(false)
const alipayUnpaidLoading = ref(false)
const alipayUnpaidForm = reactive({
  orderNo: '',
  channelResult: null as AlipayUnpaidChannelResult | null,
  reason: '',
  verified: false,
  error: '',
})

watch(detailOpen, (open) => {
  if (open) return
  alipayUnpaidOpen.value = false
  ++detailRequestVersion
  ++paymentRequestVersion
  ++refundRequestVersion
  detailLoading.value = false
  paymentStatusLoading.value = false
  refundStatusLoading.value = false
}, { flush: 'sync' })

const filters = reactive<{
  status: OrderStatus | null
  customerUsername: string
  orderNo: string
}>({
  status: null,
  customerUsername: '',
  orderNo: '',
})

const pagination = reactive({
  page: 1,
  pageSize: 25,
  pageCount: 1,
})

const refundForm = reactive({
  reason: '',
  reasonDetail: '',
})

const refundReasonOptions = [
  { label: '改变主意', value: '改变主意' },
  { label: '误下单', value: '误下单' },
  { label: '找到更优惠价格', value: '找到更优惠价格' },
  { label: '支付问题', value: '支付问题' },
  { label: '其他', value: '其他' },
]

const refundRules: FormRules = {
  reason: [
    { max: 64, message: '退款原因最多选择 64 个字符', trigger: ['blur', 'input'] },
  ],
  reasonDetail: [
    { max: 200, message: '补充说明不能超过 200 个字符', trigger: ['blur', 'input'] },
  ],
}

const pageSizeOptions = [10, 25, 50, 100]
const resultSummary = computed(() => {
  if (loading.value) return '正在加载订单…'
  if (orders.value.length === 0) return '当前条件下没有订单'
  return `第 ${pagination.page} / ${pagination.pageCount} 页，本页 ${orders.value.length} 条`
})

const pageStats = computed(() => ({
  total: orders.value.length,
  pendingPayment: orders.value.filter(order => order.status === 'PENDING_PAYMENT').length,
  awaitingShipment: orders.value.filter(order => order.status === 'PAID').length,
  fulfilling: orders.value.filter(order => order.status === 'SHIPPED' || order.status === 'DELIVERED').length,
}))

const refundOrder = computed(() => canRefundOrder(selectedOrder.value)
  ? selectedOrder.value
  : null)
const detailPaymentProvider = computed(() => selectedOrderDetail.value?.payment_provider ?? selectedOrder.value?.payment_provider ?? 'stripe')
const refundPaymentProvider = computed(() => refundStatus.value?.payment_provider ?? detailPaymentProvider.value)
const alipayUnpaidChannelResult = computed<AlipayUnpaidChannelResult | null>(() => {
  const detail = selectedOrderDetail.value
  const result = paymentStatus.value
  if (detailPaymentProvider.value !== 'alipay' || !detail?.expires_at || !result ||
    detail.order_no !== result.order_no || detail.status !== 'PENDING_PAYMENT' || result.order_status !== 'PENDING_PAYMENT' ||
    !['PENDING_PAYMENT', 'PROCESSING'].includes(result.payment_status) || !(Date.parse(detail.expires_at) <= Date.now())) return null
  if (result.failure_code === 'ALIPAY_CLOSED_REVIEW' && result.provider_raw_status === 'TRADE_CLOSED' &&
    result.amount_matches_order === true) return 'CLOSED_UNPAID'
  if (result.failure_code === 'ALIPAY_NOT_FOUND_REVIEW' && !result.provider_raw_status && !result.provider_trade_no) {
    return 'TRADE_NOT_EXIST'
  }
  return null
})
const alipayUnpaidEvidenceRule = computed(() => alipayUnpaidForm.channelResult === 'CLOSED_UNPAID'
  ? '在支付宝商家平台核对该商户订单号、交易关闭记录和资金流水，确认该笔交易从未收款。'
  : '在支付宝商家平台按商户订单号核对交易与账单，确认无收款，并核对旧收银台链接已失效。')
const canQueryRefundStatus = computed(() => {
  const detail = selectedOrderDetail.value
  if (!detail) return false
  if (detailPaymentProvider.value === 'alipay') return Boolean(detail.provider_refund_id)
  return Boolean(detail.stripe_refund_id)
    || ['REFUNDING', 'REFUND_FAILED', 'PARTIALLY_REFUNDED', 'REFUNDED'].includes(detail.payment_status)
})
const refundRecords = computed(() => {
  const result = refundStatus.value
  if (!result) return []
  if (result.refunds?.length) return result.refunds
  if (result.refunds && !result.provider_refund_id && !result.stripe_refund_id) return []
  return result.provider_refund_id || result.stripe_refund_id || result.provider_refund_status || result.refund_amount != null
    ? [result]
    : []
})
const refundAmountCheck = computed<{ label: string; type: TagProps['type'] }>(() => {
  const result = refundStatus.value
  const order = selectedOrderDetail.value
  if (!result || !order) return { label: '暂无法核验', type: 'default' }

  const currency = order.currency.toUpperCase()
  const wrongCurrency = [result.currency, ...refundRecords.value.map(record => record.currency)]
    .some(recordCurrency => recordCurrency && recordCurrency.toUpperCase() !== currency)
  const refunded = result.refunded_amount == null ? null : Number(result.refunded_amount)
  const total = Number(order.total_amount)
  if (wrongCurrency || (refunded !== null && (!Number.isFinite(refunded) || refunded < 0 || refunded > total))) {
    return { label: '退款金额或币种异常', type: 'error' }
  }
  if (refunded !== null) {
    if (refunded > 0 && refunded === total) return { label: '已足额退款', type: 'success' }
    if (refunded > 0) return { label: '部分退款', type: 'info' }
    return { label: '尚无成功退款', type: 'default' }
  }
  if (result.payment_status === 'PARTIALLY_REFUNDED') return { label: '部分退款', type: 'info' }
  if (result.refunds == null && refundRecords.value.length === 1) {
    if (result.amount_matches_order === true) return { label: '单笔金额与订单总额一致', type: 'success' }
    if (result.amount_matches_order === false) {
      const exceedsTotal = result.refund_amount != null && Number(result.refund_amount) > total
      return { label: '单笔金额与订单总额不同', type: exceedsTotal ? 'error' : 'default' }
    }
  }
  return { label: '暂无法核验', type: 'default' }
})
const canQueryPaymentStatus = computed(() => {
  const detail = selectedOrderDetail.value
  if (!detail) return false
  if (detailPaymentProvider.value === 'alipay') return Boolean(detail.alipay_started_at)
  return Boolean(detail.payment_intent_id || detail.stripe_checkout_session_id)
})

function paymentProviderLabel(provider: string | null | undefined): string {
  if (provider === 'alipay') return '支付宝'
  if (provider === 'stripe' || !provider) return 'Stripe'
  return provider
}

function statusLabel(status: OrderStatus): string {
  return ORDER_STATUS_OPTIONS.find(option => option.value === status)?.label ?? status
}

function statusTagType(status: OrderStatus): TagProps['type'] {
  const types: Record<OrderStatus, TagProps['type']> = {
    PENDING_PAYMENT: 'warning',
    PAID: 'info',
    REFUNDING: 'warning',
    REFUNDED: 'default',
    SHIPPED: 'info',
    DELIVERED: 'success',
    COMPLETED: 'success',
    CANCELLED: 'error',
    DELETED: 'default',
  }
  return types[status]
}

function localPaymentStatusLabel(status: OrderListItem['payment_status']): string {
  const labels: Record<OrderListItem['payment_status'], string> = {
    PENDING_PAYMENT: '待付款',
    PROCESSING: '支付处理中',
    PAID: '已付款',
    REFUNDING: '退款中',
    REFUND_FAILED: '退款失败',
    PARTIALLY_REFUNDED: '部分退款',
    REFUNDED: '退款成功',
    CANCELLED: '已取消',
  }
  return labels[status]
}

function canRefundOrder(order: OrderListItem | null): boolean {
  if (!order || order.status === 'REFUNDING' || order.payment_status === 'REFUNDING') return false
  const remaining = refundStatus.value?.order_no === order.order_no ? refundStatus.value.remaining_refundable_amount : null
  if (remaining != null && !(Number(remaining) > 0)) return false
  if (order.status === 'REFUNDED') {
    return order.payment_status === 'REFUND_FAILED'
  }
  if (['CANCELLED', 'DELETED'].includes(order.status)) {
    return ['PAID', 'PARTIALLY_REFUNDED', 'REFUND_FAILED'].includes(order.payment_status)
  }
  return ['PAID', 'SHIPPED', 'DELIVERED', 'COMPLETED'].includes(order.status)
    && ['PAID', 'PARTIALLY_REFUNDED'].includes(order.payment_status)
}

function refundActionLabel(order: OrderListItem | null): string {
  if (order?.payment_status === 'REFUND_FAILED') return '重试退款'
  if (order?.payment_status === 'PARTIALLY_REFUNDED') return '退剩余款'
  return '退款'
}

function openPaymentTasks(order?: OrderListItem) {
  return navigateTo({
    path: '/payment-tasks',
    query: order ? { order_no: order.order_no, order_id: String(order.id) } : {},
  })
}

function paymentStatusLabel(status: OrderCollectionStatus): string {
  const labels: Record<OrderCollectionStatus, string> = {
    REQUIRES_ACTION: '等待客户操作',
    PENDING: '待收款',
    PROCESSING: '处理中',
    SUCCEEDED: '已收款',
    FAILED: '收款失败',
    CANCELLED: '已取消',
    PARTIALLY_REFUNDED: '部分退款',
    REFUNDED: '已退款',
    UNKNOWN: '未知',
  }
  return labels[status]
}

function paymentStatusTagType(status: OrderCollectionStatus): TagProps['type'] {
  if (status === 'SUCCEEDED') return 'success'
  if (status === 'FAILED' || status === 'CANCELLED') return 'error'
  if (status === 'REQUIRES_ACTION' || status === 'PENDING') return 'warning'
  if (status === 'PROCESSING' || status === 'PARTIALLY_REFUNDED') return 'info'
  return 'default'
}

function paymentQuerySourceLabel(source: OrderPaymentStatusResponse['query_source']): string {
  const labels: Record<OrderPaymentStatusResponse['query_source'], string> = {
    PAYMENT_INTENT: 'PaymentIntent',
    CHECKOUT_SESSION: 'Checkout Session',
    ALIPAY_TRADE: '支付宝交易查询',
  }
  return labels[source]
}

function rawPaymentStatus(result: OrderPaymentStatusResponse): string {
  if ((result.payment_provider ?? result.provider) !== 'stripe') return result.provider_raw_status || '-'
  return [
    result.payment_intent_status ? `PaymentIntent: ${result.payment_intent_status}` : null,
    result.checkout_session_status ? `Session: ${result.checkout_session_status}` : null,
    result.checkout_payment_status ? `Payment: ${result.checkout_payment_status}` : null,
  ].filter(Boolean).join(' · ') || result.provider_raw_status || '-'
}

function formatDate(value: string | null): string {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return date.toLocaleString('zh-CN', { hour12: false })
}

function formatAmount(value: number | string, currency: string): string {
  const amount = Number(value)
  if (!Number.isFinite(amount)) return `${value} ${currency}`
  const normalizedCurrency = currency.trim().toUpperCase()
  try {
    return new Intl.NumberFormat('zh-CN', {
      style: 'currency',
      currency: normalizedCurrency,
    }).format(amount)
  } catch {
    return `${amount.toFixed(2)} ${normalizedCurrency}`
  }
}

function errorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const value = error as { statusMessage?: string; message?: string }
    return value.statusMessage || value.message || '未知错误'
  }
  return '未知错误'
}

async function loadOrders(isCurrent = () => true): Promise<boolean> {
  const version = ++orderListRequestVersion
  loading.value = true
  try {
    const query: OrderListQuery = {
      page: pagination.page,
      size: pagination.pageSize,
    }
    if (filters.status) query.status = filters.status
    if (filters.customerUsername.trim()) query.customer_username = filters.customerUsername.trim()
    if (filters.orderNo.trim()) query.order_no = filters.orderNo.trim()

    const data = await api.list(query)
    if (version !== orderListRequestVersion || !isCurrent()) return true
    const pageCount = Math.max(data.pagination.count, 1)
    if (pagination.page > pageCount) {
      pagination.page = pageCount
      return await loadOrders(isCurrent)
    }
    orders.value = data.list ?? []
    pagination.pageCount = pageCount

    if (selectedOrder.value) {
      selectedOrder.value = orders.value.find(order => order.id === selectedOrder.value?.id) ?? selectedOrder.value
    }
    return true
  } catch (error) {
    if (version !== orderListRequestVersion || !isCurrent()) return true
    orders.value = []
    message.error(`加载订单列表失败：${errorMessage(error)}`)
    return false
  } finally {
    if (version === orderListRequestVersion) loading.value = false
  }
}

async function searchOrders() {
  pagination.page = 1
  await loadOrders()
}

async function resetFilters() {
  filters.status = null
  filters.customerUsername = ''
  filters.orderNo = ''
  pagination.page = 1
  await loadOrders()
}

async function changePage(page: number) {
  pagination.page = page
  await loadOrders()
}

async function changePageSize(pageSize: number) {
  pagination.pageSize = pageSize
  pagination.page = 1
  await loadOrders()
}

async function openDetail(order: OrderListItem) {
  const requestVersion = ++detailRequestVersion
  alipayUnpaidOpen.value = false
  ++paymentRequestVersion
  ++refundRequestVersion
  paymentStatusLoading.value = false
  refundStatusLoading.value = false
  selectedOrder.value = order
  selectedOrderDetail.value = null
  paymentStatus.value = null
  refundStatus.value = null
  detailOpen.value = true
  detailLoading.value = true
  try {
    const detail = await api.detail(order.order_no)
    if (requestVersion !== detailRequestVersion) return
    selectedOrderDetail.value = detail
    order.status = selectedOrderDetail.value.status
    order.payment_status = selectedOrderDetail.value.payment_status
  } catch (error) {
    if (requestVersion === detailRequestVersion) message.error(`加载订单详情失败：${errorMessage(error)}`)
  } finally {
    if (requestVersion === detailRequestVersion) detailLoading.value = false
  }
  if (requestVersion === detailRequestVersion && canQueryPaymentStatus.value) {
    await loadPaymentStatus()
  }
}

async function refreshOrder(orderNo: string, isCurrent = () => true) {
  const requestVersion = detailRequestVersion
  const [detailResult, listResult] = await Promise.allSettled([api.detail(orderNo), loadOrders(isCurrent)])
  if (!isCurrent()) return
  if (detailResult.status === 'fulfilled' && requestVersion === detailRequestVersion && selectedOrder.value?.order_no === orderNo) {
    selectedOrderDetail.value = detailResult.value
    selectedOrder.value = { ...selectedOrder.value, ...detailResult.value }
  }
  if (detailResult.status === 'rejected') throw detailResult.reason
  if (listResult.status === 'rejected' || !listResult.value) throw new Error('订单列表未刷新，请点击刷新重试')
}

async function loadPaymentStatus(reconcile = false) {
  const detail = selectedOrderDetail.value
  if (!detail || !canQueryPaymentStatus.value || paymentStatusLoading.value || refundStatusLoading.value) return

  const requestVersion = ++paymentRequestVersion
  const isCurrent = () => requestVersion === paymentRequestVersion
  paymentStatusLoading.value = true
  paymentStatus.value = null
  try {
    const result = await (reconcile ? api.reconcilePayment(detail.order_no) : api.queryPaymentStatus(detail.order_no))
    if (requestVersion !== paymentRequestVersion) return
    paymentStatus.value = result
    if (!reconcile) return
    refundStatus.value = null
    for (const order of [selectedOrder.value, orders.value.find(order => order.order_no === result.order_no)]) {
      if (order?.order_no === result.order_no) {
        order.status = result.order_status
        order.payment_status = result.payment_status
      }
    }
    if (selectedOrderDetail.value?.order_no === result.order_no) {
      selectedOrderDetail.value.status = result.order_status
      selectedOrderDetail.value.payment_status = result.payment_status
      if (result.payment_intent_id) {
        selectedOrderDetail.value.payment_intent_id = result.payment_intent_id
      }
      if (result.stripe_checkout_session_id) {
        selectedOrderDetail.value.stripe_checkout_session_id = result.stripe_checkout_session_id
      }
    }
    if (reconcile) {
      try {
        await refreshOrder(result.order_no, isCurrent)
      } catch (error) {
        if (isCurrent()) message.warning(`收款核验已完成，刷新订单失败：${errorMessage(error)}`)
        return
      }
      if (!isCurrent()) return
      if (result.amount_matches_order === false) {
        message.warning(`订单 ${result.order_no} 的渠道交易与订单不一致，请核查交易号、金额及币种；本地付款状态：${localPaymentStatusLabel(result.payment_status)}`)
      } else if (result.failure_code === 'TRADE_NOT_EXIST' && (result.payment_provider ?? result.provider) === 'alipay') {
        message.info(`订单 ${result.order_no} 暂未查到支付宝交易，不代表订单已关闭，可稍后再次核验`)
      } else if (result.failure_code || result.failure_message) {
        message.warning(`订单 ${result.order_no}：${[result.failure_code, result.failure_message].filter(Boolean).join(' · ')}`)
      } else if (result.payment_status === 'PROCESSING' || ['PENDING', 'PROCESSING', 'REQUIRES_ACTION', 'UNKNOWN'].includes(result.provider_status)
        || ((result.payment_provider ?? result.provider) === 'alipay' && (result.amount_matches_order !== true || result.payment_status === 'PENDING_PAYMENT'))) {
        message.info(`订单 ${result.order_no} 尚无最终收款结果，可稍后再次核验`)
      } else {
        message.success(`订单 ${result.order_no} 已核验并同步：${localPaymentStatusLabel(result.payment_status)}`)
      }
    }
  } catch (error) {
    if (requestVersion === paymentRequestVersion) {
      message.error(`${reconcile ? '核验并同步' : '查询'}收款结果失败：${errorMessage(error)}`)
    }
  } finally {
    if (requestVersion === paymentRequestVersion) paymentStatusLoading.value = false
  }
}

function openAlipayUnpaidConfirmation() {
  const detail = selectedOrderDetail.value
  const channelResult = alipayUnpaidChannelResult.value
  if (!detail || !channelResult || alipayUnpaidLoading.value) return
  Object.assign(alipayUnpaidForm, { orderNo: detail.order_no, channelResult, reason: '', verified: false, error: '' })
  alipayUnpaidOpen.value = true
}

async function submitAlipayUnpaidConfirmation() {
  const { orderNo, channelResult, verified } = alipayUnpaidForm
  const reason = alipayUnpaidForm.reason.trim()
  if (!channelResult || !verified || alipayUnpaidLoading.value) return
  if (reason.length < 10 || reason.length > 200) {
    alipayUnpaidForm.error = '请填写 10 至 200 个字符的渠道核验记录。'
    return
  }
  const detailVersion = detailRequestVersion
  const isCurrent = () => detailVersion === detailRequestVersion && selectedOrder.value?.order_no === orderNo
  alipayUnpaidLoading.value = true
  alipayUnpaidForm.error = ''
  try {
    const result = await api.confirmAlipayUnpaid(orderNo, channelResult, reason)
    if (!isCurrent()) return
    alipayUnpaidOpen.value = false
    ++paymentRequestVersion
    paymentStatusLoading.value = false
    paymentStatus.value = null
    for (const order of [selectedOrder.value, selectedOrderDetail.value, orders.value.find(order => order.order_no === orderNo)]) {
      if (order?.order_no === orderNo) {
        order.status = result.order_status
        order.payment_status = result.payment_status
      }
    }
    message.success(`订单 ${orderNo} 已确认未付并取消`)
    try {
      await refreshOrder(orderNo, isCurrent)
      if (isCurrent()) await loadPaymentStatus()
    } catch (error) {
      if (isCurrent()) message.warning(`订单已取消，刷新失败：${errorMessage(error)}`)
    }
  } catch (error) {
    if (isCurrent()) message.error(`支付宝订单收尾失败：${errorMessage(error)}`)
  } finally {
    alipayUnpaidLoading.value = false
  }
}

async function queryRefundStatus() {
  const detail = selectedOrderDetail.value
  if (!detail || !canQueryRefundStatus.value || refundStatusLoading.value || paymentStatusLoading.value) return

  const requestVersion = ++refundRequestVersion
  const isCurrent = () => requestVersion === refundRequestVersion
  refundStatusLoading.value = true
  refundStatus.value = null
  try {
    const result = await api.queryRefundStatus(detail.order_no)
    if (!isCurrent()) return
    refundStatus.value = result
    if (selectedOrder.value?.order_no === result.order_no) {
      selectedOrder.value.status = result.order_status
      selectedOrder.value.payment_status = result.payment_status
    }
    const listOrder = orders.value.find(order => order.order_no === result.order_no)
    if (listOrder) {
      listOrder.status = result.order_status
      listOrder.payment_status = result.payment_status
    }
    if (selectedOrderDetail.value?.order_no === result.order_no) {
      selectedOrderDetail.value.status = result.order_status
      selectedOrderDetail.value.payment_status = result.payment_status
    }
    if (result.payment_status === 'REFUND_FAILED') {
      message.error(`订单 ${result.order_no} 退款失败，请在支付任务中核查处理记录`)
    } else if (result.payment_status === 'REFUNDING') {
      message.info(`订单 ${result.order_no} 仍在退款中。长时间未完成可查看支付任务。`)
    } else if (refundAmountCheck.value.type === 'error') {
      message.warning(`订单 ${result.order_no} 的退款金额或币种异常，请核查逐笔记录`)
    } else {
      message.success(`订单 ${result.order_no}：${localPaymentStatusLabel(result.payment_status)}`)
    }
    try {
      await refreshOrder(result.order_no, isCurrent)
    } catch (error) {
      if (isCurrent()) message.warning(`退款状态已查询，刷新订单失败：${errorMessage(error)}`)
    }
  } catch (error) {
    if (isCurrent()) message.error(`查询${paymentProviderLabel(refundPaymentProvider.value)}退款状态失败：${errorMessage(error)}`)
  } finally {
    if (isCurrent()) refundStatusLoading.value = false
  }
}

function productSnapshotLabel(snapshot: string): string {
  try {
    const value = JSON.parse(snapshot) as { name?: string; color?: string; size?: string; sku?: string; variantAttributes?: Record<string, string> }
    const topSize = value.variantAttributes?.top_size
    const bottomSize = value.variantAttributes?.bottom_size
    return [value.name, value.color, value.size || [topSize, bottomSize].filter(Boolean).join('/'), value.sku]
      .filter(Boolean)
      .join(' · ') || snapshot
  } catch {
    return snapshot
  }
}

function openRefund(order: OrderListItem) {
  if (!canRefundOrder(order) || (refundStatusLoading.value && selectedOrderDetail.value?.order_no === order.order_no)) return
  detailOpen.value = false
  selectedOrder.value = order
  refundForm.reason = ''
  refundForm.reasonDetail = ''
  refundOpen.value = true
}

function closeRefund() {
  if (refundLoading.value) return
  refundOpen.value = false
  refundForm.reason = ''
  refundForm.reasonDetail = ''
  refundFormRef.value?.restoreValidation()
}

async function submitRefund() {
  if (refundLoading.value) return
  refundLoading.value = true
  try {
    try {
      await refundFormRef.value?.validate()
    } catch {
      return
    }

    const order = refundOrder.value
    if (!order) {
      message.warning('当前订单状态或剩余可退金额不符合退款条件，请刷新订单后核查')
      return
    }

    const result = await api.refund(order.order_no, refundForm.reason.trim() || undefined, refundForm.reasonDetail.trim() || undefined)
    const matchedOrder = orders.value.find(item => item.id === result.id)
    if (matchedOrder) {
      matchedOrder.status = result.status
      matchedOrder.payment_status = result.payment_status
      matchedOrder.updated_at = result.updated_at
    }
    if (selectedOrder.value?.id === result.id) {
      selectedOrder.value = {
        ...selectedOrder.value,
        status: result.status,
        payment_status: result.payment_status,
        updated_at: result.updated_at,
      }
    }
    refundOpen.value = false
    refundStatus.value = null
    refundForm.reason = ''
    refundForm.reasonDetail = ''
    message.success(`订单 ${result.order_no} 已提交退款`)
    await loadOrders()
  } catch (error) {
    message.error(`退款失败：${errorMessage(error)}`)
  } finally {
    refundLoading.value = false
  }
}

function confirmDelete(order: OrderListItem) {
  const physicallyDelete = order.status === 'DELETED'
  confirmDeleteRequest({
    tone: physicallyDelete ? 'error' : 'warning',
    title: physicallyDelete ? '永久删除订单' : '删除订单',
    content: physicallyDelete
      ? `订单 ${order.order_no} 已处于删除状态，再次删除会从数据库永久移除且无法恢复。`
      : `确认删除订单 ${order.order_no}？本次只会将订单标记为已删除。`,
    positiveText: physicallyDelete ? '永久删除' : '删除',
    onConfirm: async () => {
      deletingOrderNo.value = order.order_no
      try {
        if (physicallyDelete) {
          await api.permanentlyDeleteOrder(order.order_no)
        } else {
          await api.deleteOrder(order.order_no)
        }
        detailOpen.value = false
        selectedOrder.value = null
        selectedOrderDetail.value = null
        message.success(physicallyDelete ? '订单已永久删除' : '订单已标记为删除')
        await loadOrders()
      } catch (error) {
        message.error(`${physicallyDelete ? '永久删除' : '删除'}失败：${errorMessage(error)}`)
      } finally {
        deletingOrderNo.value = null
      }
    },
  })
}

function canDeleteOrder(order: OrderListItem): boolean {
  return ['CANCELLED', 'DELIVERED', 'COMPLETED', 'DELETED'].includes(order.status)
}

function exportCurrentPage() {
  if (orders.value.length === 0) {
    message.warning('当前没有可导出的订单')
    return
  }

  const escapeCsv = (value: unknown) => `"${String(value ?? '').replaceAll('"', '""')}"`
  const rows = [
    ['订单号', '客户用户名', '状态', '付款状态', '订单金额', '币种', '创建时间', '更新时间'],
    ...orders.value.map(order => [
      order.order_no,
      order.customer_username,
      statusLabel(order.status),
      localPaymentStatusLabel(order.payment_status),
      order.total_amount,
      order.currency,
      formatDate(order.created_at),
      formatDate(order.updated_at),
    ]),
  ]
  const csv = rows.map(row => row.map(escapeCsv).join(',')).join('\r\n')
  const blob = new Blob([`\uFEFF${csv}`], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `orders-page-${pagination.page}.csv`
  link.click()
  URL.revokeObjectURL(url)
}

const columns: DataTableColumns<OrderListItem> = [
  {
    title: '订单号',
    key: 'order_no',
    width: 190,
    fixed: 'left',
    ellipsis: { tooltip: true },
    render: row => h(
      NButton,
      { text: true, type: 'primary', onClick: () => openDetail(row) },
      { default: () => row.order_no },
    ),
  },
  {
    title: '客户用户名',
    key: 'customer_username',
    width: 140,
  },
  {
    title: '状态',
    key: 'status',
    width: 135,
    render: row => h(
      NTag,
      { size: 'small', type: statusTagType(row.status), bordered: false },
      { default: () => statusLabel(row.status) },
    ),
  },
  {
    title: '付款状态',
    key: 'payment_status',
    width: 135,
    render: row => h('div', [
      h(
        NTag,
        { size: 'small', type: row.payment_status === 'REFUND_FAILED' ? 'error' : 'default', bordered: false },
        { default: () => localPaymentStatusLabel(row.payment_status) },
      ),
      h('div', { class: 'payment-provider-caption' }, paymentProviderLabel(row.payment_provider)),
    ]),
  },
  {
    title: '订单金额',
    key: 'total_amount',
    width: 145,
    align: 'right',
    render: row => formatAmount(row.total_amount, row.currency),
  },
  {
    title: '创建时间',
    key: 'created_at',
    width: 180,
    render: row => formatDate(row.created_at),
  },
  {
    title: '更新时间',
    key: 'updated_at',
    width: 180,
    render: row => formatDate(row.updated_at),
  },
  {
    title: '操作',
    key: 'actions',
    width: 310,
    fixed: 'right',
    render: row => h('div', { class: 'table-actions' }, [
      h(
        NButton,
        { size: 'small', tertiary: true, onClick: () => openDetail(row) },
        { default: () => '查看' },
      ),
      h(
        NButton,
        {
          size: 'small',
          tertiary: true,
          type: row.payment_status === 'REFUNDING' || row.status === 'REFUNDING' ? 'warning' : 'error',
          disabled: row.payment_status !== 'REFUNDING' && row.status !== 'REFUNDING' && !canRefundOrder(row),
          onClick: () => row.payment_status === 'REFUNDING' || row.status === 'REFUNDING' ? openPaymentTasks(row) : openRefund(row),
        },
        { default: () => row.payment_status === 'REFUNDING' || row.status === 'REFUNDING' ? '查看退款任务' : refundActionLabel(row) },
      ),
      h(
        NButton,
        {
          size: 'small',
          tertiary: true,
          type: 'primary',
          disabled: row.status === 'DELETED',
          onClick: () => navigateTo({ path: '/shipments', query: { order_no: row.order_no } }),
        },
        { default: () => '物流' },
      ),
      h(
        NButton,
        {
          size: 'small',
          tertiary: true,
          type: 'error',
          disabled: !canDeleteOrder(row),
          loading: deletingOrderNo.value === row.order_no,
          onClick: () => confirmDelete(row),
        },
        { default: () => row.status === 'DELETED' ? '永久删除' : '删除' },
      ),
    ]),
  },
]

onMounted(async () => {
  const orderNo = typeof route.query.order_no === 'string' ? route.query.order_no : ''
  if (orderNo) filters.orderNo = orderNo
  await loadOrders()
  const order = orders.value.find(item => item.order_no === orderNo)
  if (order) await openDetail(order)
})
</script>

<template>
  <div class="order-page">
    <NSpace vertical :size="12">
      <div class="page-heading">
        <div>
          <h2>订单管理</h2>
          <NText depth="3">查询订单状态与金额，并处理已收到付款订单的退款。</NText>
        </div>
        <NSpace>
          <NButton @click="openPaymentTasks()">支付任务</NButton>
          <NButton :disabled="loading || orders.length === 0" @click="exportCurrentPage">
            导出本页
          </NButton>
          <NButton :loading="loading" @click="loadOrders()">
            刷新
          </NButton>
        </NSpace>
      </div>

      <NGrid cols="1 s:2 m:4" :x-gap="12" :y-gap="12" responsive="screen">
        <NGridItem>
          <NCard size="small" :bordered="false">
            <NStatistic label="本页订单" :value="pageStats.total" />
          </NCard>
        </NGridItem>
        <NGridItem>
          <NCard size="small" :bordered="false">
            <NStatistic label="待付款" :value="pageStats.pendingPayment" />
          </NCard>
        </NGridItem>
        <NGridItem>
          <NCard size="small" :bordered="false">
            <NStatistic label="待发货" :value="pageStats.awaitingShipment" />
          </NCard>
        </NGridItem>
        <NGridItem>
          <NCard size="small" :bordered="false">
            <NStatistic label="配送中" :value="pageStats.fulfilling" />
          </NCard>
        </NGridItem>
      </NGrid>

      <NCard size="small" :bordered="false">
        <NGrid cols="1 s:2 m:3" :x-gap="12" :y-gap="4" responsive="screen">
          <NFormItemGi label="订单状态">
            <NSelect
              v-model:value="filters.status"
              :options="ORDER_STATUS_OPTIONS"
              clearable
              placeholder="全部状态"
            />
          </NFormItemGi>
          <NFormItemGi label="客户用户名">
            <NInput
              v-model:value="filters.customerUsername"
              maxlength="50"
              clearable
              placeholder="精确查询"
              @keyup.enter="searchOrders"
            />
          </NFormItemGi>
          <NFormItemGi label="订单号">
            <NInput
              v-model:value="filters.orderNo"
              maxlength="32"
              clearable
              placeholder="精确查询"
              @keyup.enter="searchOrders"
            />
          </NFormItemGi>
        </NGrid>
        <NSpace justify="end">
          <NButton :disabled="loading" @click="resetFilters">重置</NButton>
          <NButton type="primary" :loading="loading" @click="searchOrders">
            查询
          </NButton>
        </NSpace>
      </NCard>

      <NCard size="small" :bordered="false">
        <template #header>
          <div class="table-header">
            <span>订单列表</span>
            <NText depth="3" class="result-summary">{{ resultSummary }}</NText>
          </div>
        </template>

        <NDataTable
          :columns="columns"
          :data="orders"
          :loading="loading"
          :pagination="false"
          :scroll-x="1325"
          :row-key="row => row.id"
          size="small"
        />

        <div class="pagination-bar">
          <NPagination
            :page="pagination.page"
            :page-size="pagination.pageSize"
            :page-count="pagination.pageCount"
            :page-sizes="pageSizeOptions"
            show-size-picker
            :disabled="loading"
            @update:page="changePage"
            @update:page-size="changePageSize"
          />
        </div>
      </NCard>
    </NSpace>

    <NDrawer v-model:show="detailOpen" :width="520" placement="right">
      <NDrawerContent title="订单概览" closable>
        <template v-if="selectedOrder">
          <NSpin :show="detailLoading">
          <NSpace vertical :size="20">
            <div class="detail-heading">
              <div>
                <NText depth="3">订单号</NText>
                <div class="order-number">{{ selectedOrder.order_no }}</div>
              </div>
              <NTag :type="statusTagType(selectedOrder.status)" :bordered="false">
                {{ statusLabel(selectedOrder.status) }}
              </NTag>
            </div>

            <NAlert
              v-if="selectedOrder.payment_status === 'REFUNDING' || selectedOrder.status === 'REFUNDING'"
              title="退款处理中"
              type="warning"
              :bordered="false"
            >
              退款申请已提交，请勿重复申请。可查询退款状态。长时间未完成时，请到支付任务核查处理记录。
              <div class="detail-block">
                <NButton size="small" secondary type="warning" @click="openPaymentTasks(selectedOrder)">查看支付任务</NButton>
              </div>
            </NAlert>
            <NAlert
              v-else-if="selectedOrder.payment_status === 'REFUND_FAILED'"
              title="退款失败"
              type="error"
              :bordered="false"
            >
              <template v-if="selectedOrder.status === 'REFUNDED'">渠道退款失败或退回，订单仍因退款作废。核查逐笔记录后可重试剩余退款。</template>
              <template v-else>退款未完成，订单仍为{{ statusLabel(selectedOrder.status) }}。请核查当前订单的支付任务。</template>
              <div class="detail-block">
                <NButton size="small" secondary @click="openPaymentTasks(selectedOrder)">查看支付任务</NButton>
              </div>
            </NAlert>
            <NAlert
              v-else-if="selectedOrder.payment_status === 'PROCESSING'"
              title="支付处理中"
              type="info"
              :bordered="false"
            >
              客户已提交付款，正在等待到账。可点击“核验并同步收款结果”获取渠道结果并同步本地状态。
            </NAlert>
            <NAlert
              v-else-if="canRefundOrder(selectedOrder)"
              :title="selectedOrder.payment_status === 'PARTIALLY_REFUNDED' ? '可退还剩余款项' : '订单可以退款'"
              type="info"
              :bordered="false"
            >
              退款仅退还尚未退回的款项，处理结果以付款状态为准。已取消或删除的订单保留原订单状态。
            </NAlert>
            <NAlert
              v-else-if="selectedOrder.status === 'CANCELLED'"
              title="订单已取消"
              type="error"
              :bordered="false"
            >
              已取消订单不能进入后续履约流程；补偿退款失败时可重试退款。
            </NAlert>
            <NAlert
              v-else-if="selectedOrder.status === 'DELETED'"
              title="订单已逻辑删除"
              type="warning"
              :bordered="false"
            >
              再次删除会永久移除订单；存在关联运单或售后工单时，后端会拒绝永久删除。
            </NAlert>

            <NDescriptions label-placement="top" bordered :column="2">
              <NDescriptionsItem label="客户用户名">
                {{ selectedOrder.customer_username }}
              </NDescriptionsItem>
              <NDescriptionsItem label="订单 ID">
                {{ selectedOrder.id }}
              </NDescriptionsItem>
              <NDescriptionsItem label="订单金额">
                <strong>{{ formatAmount(selectedOrder.total_amount, selectedOrder.currency) }}</strong>
              </NDescriptionsItem>
              <NDescriptionsItem label="币种">
                {{ selectedOrder.currency.toUpperCase() }}
              </NDescriptionsItem>
              <NDescriptionsItem label="创建时间">
                {{ formatDate(selectedOrder.created_at) }}
              </NDescriptionsItem>
              <NDescriptionsItem label="更新时间">
                {{ formatDate(selectedOrder.updated_at) }}
              </NDescriptionsItem>
              <NDescriptionsItem label="本地付款状态">
                {{ localPaymentStatusLabel(selectedOrder.payment_status) }}
              </NDescriptionsItem>
              <NDescriptionsItem label="支付渠道">
                {{ paymentProviderLabel(detailPaymentProvider) }}
              </NDescriptionsItem>
              <NDescriptionsItem v-if="selectedOrderDetail?.refund_reason" label="退款原因">
                {{ selectedOrderDetail?.refund_reason }}
              </NDescriptionsItem>
              <NDescriptionsItem v-if="selectedOrderDetail?.refund_reason_detail" label="退款补充说明" :span="2">
                {{ selectedOrderDetail?.refund_reason_detail }}
              </NDescriptionsItem>
            </NDescriptions>

            <template v-if="selectedOrderDetail">
              <div>
                <NText strong>金额明细</NText>
                <NDescriptions class="detail-block" label-placement="top" bordered :column="2" size="small">
                  <NDescriptionsItem label="商品小计">
                    {{ formatAmount(selectedOrderDetail.items_subtotal, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="运费">
                    {{ formatAmount(selectedOrderDetail.shipping_fee, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="税费">
                    {{ formatAmount(selectedOrderDetail.tax_amount, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="优惠">
                    {{ formatAmount(selectedOrderDetail.discount_amount, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                </NDescriptions>
              </div>

              <div>
                <div class="detail-section-heading">
                  <NText strong>收款核验</NText>
                  <NSpace>
                    <NButton
                      v-if="alipayUnpaidChannelResult"
                      size="small"
                      secondary
                      type="warning"
                      :disabled="alipayUnpaidLoading || paymentStatusLoading"
                      @click="openAlipayUnpaidConfirmation"
                    >
                      确认支付宝未付并回库
                    </NButton>
                    <NButton
                      size="small"
                      secondary
                      :disabled="!canQueryPaymentStatus || paymentStatusLoading || refundStatusLoading"
                      @click="loadPaymentStatus()"
                    >
                      只读查单
                    </NButton>
                    <NButton
                      size="small"
                      secondary
                      type="primary"
                      :disabled="!canQueryPaymentStatus || paymentStatusLoading || refundStatusLoading"
                      @click="loadPaymentStatus(true)"
                    >
                      <template #icon><RefreshCw :size="16" /></template>
                      核验并同步收款结果
                    </NButton>
                  </NSpace>
                </div>

                <NDescriptions
                  v-if="detailPaymentProvider === 'alipay' || selectedOrderDetail.payment_reconciled_at"
                  class="detail-block"
                  label-placement="top"
                  bordered
                  :column="2"
                  size="small"
                >
                  <template v-if="detailPaymentProvider === 'alipay'">
                    <NDescriptionsItem label="商户订单号" :span="2">
                      <span class="payment-reference">{{ selectedOrderDetail.merchant_trade_no || '—' }}</span>
                    </NDescriptionsItem>
                    <NDescriptionsItem label="支付宝商户 PID" :span="2">
                      <span class="payment-reference">{{ selectedOrderDetail.alipay_seller_id || '—' }}</span>
                    </NDescriptionsItem>
                    <NDescriptionsItem label="已绑定支付宝交易号" :span="2">
                      <span class="payment-reference">{{ selectedOrderDetail.provider_trade_no || '—' }}</span>
                    </NDescriptionsItem>
                  </template>
                  <NDescriptionsItem v-if="selectedOrderDetail.payment_reconciled_at" label="最近对账时间" :span="2">
                    {{ formatDate(selectedOrderDetail.payment_reconciled_at) }}
                  </NDescriptionsItem>
                </NDescriptions>

                <NAlert
                  v-if="!canQueryPaymentStatus"
                  class="detail-block"
                  type="default"
                  :bordered="false"
                  :title="`暂无${paymentProviderLabel(detailPaymentProvider)}支付记录`"
                >
                  {{ detailPaymentProvider === 'alipay' ? '当前订单尚未发起支付宝付款。' : '当前订单还没有 PaymentIntent 或 Checkout Session。' }}
                </NAlert>

                <NDescriptions
                  v-else-if="paymentStatus"
                  class="detail-block"
                  label-placement="top"
                  bordered
                  :column="2"
                  size="small"
                >
                  <NDescriptionsItem label="支付渠道">
                    {{ paymentProviderLabel(paymentStatus.payment_provider ?? paymentStatus.provider) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="渠道收款状态">
                    <NTag :type="paymentStatusTagType(paymentStatus.provider_status)" :bordered="false" size="small">
                      {{ paymentStatusLabel(paymentStatus.provider_status) }}（{{ paymentStatus.provider_status }}）
                    </NTag>
                  </NDescriptionsItem>
                  <NDescriptionsItem label="本地订单状态">
                    {{ statusLabel(paymentStatus.order_status) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="本地付款状态">
                    {{ localPaymentStatusLabel(paymentStatus.payment_status) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="查询来源">
                    {{ paymentQuerySourceLabel(paymentStatus.query_source) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="渠道金额与币种">
                    <template v-if="paymentStatus.amount !== null && paymentStatus.currency">
                      {{ formatAmount(paymentStatus.amount, paymentStatus.currency) }}
                    </template>
                    <template v-else>-</template>
                  </NDescriptionsItem>
                  <NDescriptionsItem label="渠道交易核验">
                    <NTag
                      size="small"
                      :bordered="false"
                      :type="paymentStatus.amount_matches_order === true ? 'success' : paymentStatus.amount_matches_order === false ? 'error' : 'default'"
                    >
                      {{ paymentStatus.amount_matches_order === true ? '交易与订单一致' : paymentStatus.amount_matches_order === false ? '渠道交易与订单不一致' : '暂无法核验' }}
                    </NTag>
                  </NDescriptionsItem>
                  <NDescriptionsItem label="渠道原始状态" :span="2">
                    {{ rawPaymentStatus(paymentStatus) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem v-if="(paymentStatus.payment_provider ?? paymentStatus.provider) === 'alipay'" label="查询返回的支付宝交易号" :span="2">
                    <span class="payment-reference">{{ paymentStatus.provider_trade_no || '—' }}</span>
                  </NDescriptionsItem>
                  <template v-if="(paymentStatus.payment_provider ?? paymentStatus.provider) === 'stripe'">
                    <NDescriptionsItem label="PaymentIntent ID" :span="2">
                      <span class="payment-reference">{{ paymentStatus.payment_intent_id || '-' }}</span>
                    </NDescriptionsItem>
                    <NDescriptionsItem label="Checkout Session ID" :span="2">
                      <span class="payment-reference">{{ paymentStatus.stripe_checkout_session_id || '-' }}</span>
                    </NDescriptionsItem>
                  </template>
                  <NDescriptionsItem
                    v-if="paymentStatus.failure_code || paymentStatus.failure_message"
                    label="失败信息"
                    :span="2"
                  >
                    {{ paymentStatus.failure_code === 'TRADE_NOT_EXIST' && detailPaymentProvider === 'alipay' ? '暂未查到支付宝交易，不代表订单已关闭。' : [paymentStatus.failure_code, paymentStatus.failure_message].filter(Boolean).join(' · ') }}
                  </NDescriptionsItem>
                </NDescriptions>

                <NEmpty
                  v-if="canQueryPaymentStatus && !paymentStatus"
                  class="payment-empty"
                  size="small"
                  :description="paymentStatusLoading ? '正在获取收款结果' : '未获取到收款结果，可重新查询'"
                />
              </div>

              <div v-if="canQueryRefundStatus || refundStatus">
                <div class="detail-section-heading">
                  <NText strong>{{ paymentProviderLabel(refundPaymentProvider) }}退款状态</NText>
                  <NButton size="small" secondary type="warning" :loading="refundStatusLoading" :disabled="!canQueryRefundStatus || paymentStatusLoading" @click="queryRefundStatus">
                    <template #icon><RefreshCw :size="16" /></template>
                    查询退款
                  </NButton>
                </div>
                <NText v-if="detailPaymentProvider === 'alipay' && selectedOrderDetail.provider_refund_id" depth="3">
                  支付宝退款请求号：<span class="payment-reference">{{ selectedOrderDetail.provider_refund_id }}</span>
                </NText>
                <NDescriptions v-if="refundStatus" class="detail-block" label-placement="top" bordered :column="2" size="small">
                  <NDescriptionsItem label="本地订单状态">{{ statusLabel(refundStatus.order_status) }}</NDescriptionsItem>
                  <NDescriptionsItem label="本地付款状态">{{ localPaymentStatusLabel(refundStatus.payment_status) }}</NDescriptionsItem>
                  <NDescriptionsItem label="累计已退">
                    {{ refundStatus.refunded_amount == null ? '—' : formatAmount(refundStatus.refunded_amount, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="剩余可退">
                    {{ refundStatus.payment_status === 'REFUNDING' ? '退款处理中，暂不可再次申请' : refundStatus.remaining_refundable_amount == null ? '—' : formatAmount(refundStatus.remaining_refundable_amount, selectedOrderDetail.currency) }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="退款金额核验" :span="2">
                    <NTag :type="refundAmountCheck.type" :bordered="false" size="small">
                      {{ refundAmountCheck.label }}
                    </NTag>
                  </NDescriptionsItem>
                </NDescriptions>
                <NEmpty v-else class="payment-empty" size="small" :description="refundStatusLoading ? '正在获取退款状态' : '尚未查询退款状态'" />
                <div v-if="refundStatus" class="detail-block">
                  <NText strong>逐笔退款</NText>
                  <NList v-if="refundRecords.length" size="small">
                    <NListItem v-for="(record, index) in refundRecords" :key="record.provider_refund_id || record.stripe_refund_id || index">
                      <div class="refund-record">
                        <span>
                          <NText depth="3">{{ refundPaymentProvider === 'alipay' ? '支付宝退款请求号' : 'Stripe 退款 ID' }} </NText>
                          <span class="payment-reference">{{ record.provider_refund_id || record.stripe_refund_id || '—' }}</span>
                        </span>
                        <NText depth="2">{{ record.provider_refund_status || '状态未知' }}</NText>
                        <NText strong>{{ record.refund_amount == null ? '—' : formatAmount(record.refund_amount, record.currency || selectedOrderDetail.currency) }}</NText>
                      </div>
                    </NListItem>
                  </NList>
                  <NEmpty v-else class="payment-empty" size="small" description="暂无退款记录" />
                </div>
              </div>

              <div>
                <NText strong>收货信息</NText>
                <NDescriptions class="detail-block" label-placement="top" bordered :column="2" size="small">
                  <NDescriptionsItem label="收件人">{{ selectedOrderDetail.shipping_address.name }}</NDescriptionsItem>
                  <NDescriptionsItem label="联系电话">{{ selectedOrderDetail.shipping_address.phone }}</NDescriptionsItem>
                  <NDescriptionsItem label="地址" :span="2">
                    {{ [
                      selectedOrderDetail.shipping_address.country,
                      selectedOrderDetail.shipping_address.state_or_province,
                      selectedOrderDetail.shipping_address.city,
                      selectedOrderDetail.shipping_address.district,
                      selectedOrderDetail.shipping_address.address1,
                      selectedOrderDetail.shipping_address.address2,
                    ].filter(Boolean).join(' ') }}
                  </NDescriptionsItem>
                  <NDescriptionsItem label="客户留言" :span="2">
                    {{ selectedOrderDetail.client_message || '-' }}
                  </NDescriptionsItem>
                </NDescriptions>
              </div>

              <div>
                <NText strong>商品明细</NText>
                <NList class="detail-block" bordered>
                  <NListItem v-for="item in selectedOrderDetail.items" :key="item.id">
                    <div class="order-item-row">
                      <div>
                        <div class="order-item-name">{{ productSnapshotLabel(item.product_snapshot) }}</div>
                        <NText depth="3">{{ item.sku }} · SKU #{{ item.variant_id }} · 商品 #{{ item.product_id }}</NText>
                      </div>
                      <div class="order-item-values">
                        <div>{{ formatAmount(item.unit_price, selectedOrderDetail.currency) }} × {{ item.quantity }} 件</div>
                        <NTag size="small" :type="item.allocated ? 'success' : 'default'" :bordered="false">
                          {{ item.allocated ? '已分配' : '待发货' }}
                        </NTag>
                        <strong>{{ formatAmount(item.line_total, selectedOrderDetail.currency) }}</strong>
                      </div>
                    </div>
                  </NListItem>
                </NList>
              </div>
            </template>

            <div>
              <NText strong>订单流程</NText>
              <div class="status-flow">
                <NSteps
                  :current="selectedOrder.status === 'PENDING_PAYMENT' ? 1
                    : selectedOrder.status === 'PAID' ? 2
                      : selectedOrder.status === 'SHIPPED' ? 3
                        : selectedOrder.status === 'DELIVERED' || selectedOrder.status === 'COMPLETED' ? 4
                          : 1"
                  :status="selectedOrder.status === 'CANCELLED' || selectedOrder.status === 'DELETED' ? 'error' : 'process'"
                  size="small"
                >
                  <NStep title="下单" />
                  <NStep title="支付" />
                  <NStep title="发货" />
                  <NStep title="完成" />
                </NSteps>
              </div>
            </div>
          </NSpace>
          </NSpin>
        </template>

        <template #footer>
          <NSpace justify="end">
            <NButton @click="detailOpen = false">关闭</NButton>
            <NButton
              type="error"
              :disabled="refundStatusLoading || !canRefundOrder(selectedOrder)"
              @click="selectedOrder && openRefund(selectedOrder)"
            >
              {{ refundActionLabel(selectedOrder) }}
            </NButton>
            <NButton
              type="error"
              :disabled="!selectedOrder || !canDeleteOrder(selectedOrder)"
              :loading="deletingOrderNo === selectedOrder?.order_no"
              @click="selectedOrder && confirmDelete(selectedOrder)"
            >
              {{ selectedOrder?.status === 'DELETED' ? '永久删除' : '删除' }}
            </NButton>
          </NSpace>
        </template>
      </NDrawerContent>
    </NDrawer>

    <NModal
      v-model:show="alipayUnpaidOpen"
      preset="card"
      title="确认支付宝未付并回库"
      :style="{ width: 'min(520px, calc(100vw - 32px))' }"
      :mask-closable="!alipayUnpaidLoading"
      :closable="!alipayUnpaidLoading"
      :close-on-esc="!alipayUnpaidLoading"
    >
      <NSpace vertical :size="16">
        <NAlert type="warning" :bordered="false">
          商户订单号 {{ alipayUnpaidForm.orderNo }}。{{ alipayUnpaidEvidenceRule }}提交后系统会重新查单，条件满足时取消订单并回库。
        </NAlert>
        <NFormItem
          label="渠道核验记录"
          :validation-status="alipayUnpaidForm.error ? 'error' : undefined"
          :feedback="alipayUnpaidForm.error || undefined"
        >
          <div style="width: 100%">
            <NInput
              v-model:value="alipayUnpaidForm.reason"
              type="textarea"
              placeholder="请输入渠道核验记录"
              :maxlength="200"
              show-count
              :autosize="{ minRows: 3, maxRows: 6 }"
              :disabled="alipayUnpaidLoading"
              @update:value="alipayUnpaidForm.error = ''"
            />
            <NText depth="3" class="refund-field-hint">填写 10 至 200 个字符，记录核验时间、渠道凭据及未收款的结论。</NText>
          </div>
        </NFormItem>
        <NCheckbox v-model:checked="alipayUnpaidForm.verified" :disabled="alipayUnpaidLoading">
          我已在支付宝商家平台完成上述核验
        </NCheckbox>
      </NSpace>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="alipayUnpaidLoading" @click="alipayUnpaidOpen = false">取消</NButton>
          <NButton
            type="warning"
            :loading="alipayUnpaidLoading"
            :disabled="!alipayUnpaidForm.verified"
            @click="submitAlipayUnpaidConfirmation"
          >
            重新查单并回库
          </NButton>
        </NSpace>
      </template>
    </NModal>

    <NModal
      v-model:show="refundOpen"
      preset="card"
      title="订单退款"
      :style="{ width: 'min(520px, calc(100vw - 32px))' }"
      :mask-closable="!refundLoading"
      :closable="!refundLoading"
      :close-on-esc="!refundLoading"
    >
      <NSpace v-if="refundOrder" vertical :size="16">
        <NAlert type="warning" :bordered="false">
          确认对订单 <strong>{{ refundOrder.order_no }}</strong> {{ refundActionLabel(refundOrder) }}？本次申请退还剩余可退金额，实际金额由支付渠道确认。
        </NAlert>
        <NDescriptions :column="2" label-placement="top" size="small">
          <NDescriptionsItem label="客户用户名">{{ refundOrder.customer_username }}</NDescriptionsItem>
          <NDescriptionsItem label="订单总额">
            {{ formatAmount(refundOrder.total_amount, refundOrder.currency) }}
          </NDescriptionsItem>
          <NDescriptionsItem label="原支付渠道" :span="2">
            {{ paymentProviderLabel(refundOrder.payment_provider) }}
          </NDescriptionsItem>
          <NDescriptionsItem label="退款范围" :span="2">尚未退回的全部款项；订单总额不代表本次退款金额。</NDescriptionsItem>
        </NDescriptions>
        <NForm ref="refundFormRef" :model="refundForm" :rules="refundRules">
          <NFormItem label="退款原因（可选）" path="reason">
            <NSelect
              v-model:value="refundForm.reason"
              :options="refundReasonOptions"
              clearable
              placeholder="请选择退款原因"
              :disabled="refundLoading"
            />
            <NText depth="3" class="refund-field-hint">可选原因最长 64 个字符，也可以留空。</NText>
          </NFormItem>
          <NFormItem label="补充说明（可选）" path="reasonDetail">
            <NInput
              v-model:value="refundForm.reasonDetail"
              type="textarea"
              maxlength="200"
              show-count
              :autosize="{ minRows: 3, maxRows: 6 }"
              placeholder="可填写退款补充说明"
              :disabled="refundLoading"
            />
            <NText depth="3" class="refund-field-hint">补充说明可留空，最多 200 个字符。</NText>
          </NFormItem>
        </NForm>
      </NSpace>

      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="refundLoading" @click="closeRefund">取消</NButton>
          <NButton type="error" :loading="refundLoading" @click="submitRefund">
            确认退款
          </NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.order-page {
  display: flex;
  flex-direction: column;
}

.page-heading,
.table-header,
.detail-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.page-heading h2 {
  margin: 0 0 4px;
  font-size: 22px;
}

.result-summary {
  font-size: 13px;
  font-weight: 400;
}

.pagination-bar {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}

.order-number {
  margin-top: 4px;
  font-size: 18px;
  font-weight: 650;
  word-break: break-all;
}

.status-flow {
  margin-top: 16px;
}

.detail-block {
  margin-top: 10px;
}

.detail-section-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.payment-empty {
  padding: 20px 0 4px;
}

:deep(.payment-provider-caption) {
  margin-top: 3px;
  font-size: 12px;
}

.payment-reference {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  overflow-wrap: anywhere;
}

.refund-record {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 12px;
}

.refund-field-hint {
  display: block;
  margin-top: -6px;
  font-size: 12px;
}

.order-item-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  width: 100%;
}

.order-item-name {
  margin-bottom: 4px;
  font-weight: 600;
}

.order-item-values {
  display: flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
}

:deep(.table-actions) {
  display: flex;
  gap: 8px;
}

@media (max-width: 640px) {
  .page-heading,
  .table-header,
  .detail-heading {
    align-items: flex-start;
    flex-direction: column;
  }

  .order-item-row,
  .order-item-values {
    align-items: flex-start;
    flex-direction: column;
  }

}
</style>
