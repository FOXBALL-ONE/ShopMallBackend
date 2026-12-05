<script setup lang="ts">
import { ArrowLeft, RefreshCw } from '@lucide/vue'
import { computed, h, onMounted, reactive, ref, watch } from 'vue'
import type { DataTableColumns, FormInst, FormRules, TagProps } from 'naive-ui'
import { NButton, NTag, useMessage } from 'naive-ui'
import type { MailReviewOutcome, PaymentTask, PaymentTaskMailReviewHistory, PaymentTaskQuery, PaymentTaskStatus, PaymentTaskSummary } from '~/types/payment-task'

definePageMeta({ layout: 'default' })

const api = usePaymentTaskApi()
const route = useRoute()
const message = useMessage()
const tasks = ref<PaymentTask[]>([])
const summary = ref<PaymentTaskSummary | null>(null)
const loading = ref(false)
const listError = ref('')
const summaryError = ref('')
const status = ref<PaymentTaskStatus | null>(null)
const pagination = reactive({ page: 1, pageSize: 20, total: 0 })
const retryOpen = ref(false)
const retryLoading = ref(false)
const retryTask = ref<PaymentTask | null>(null)
const retryForm = reactive({ reason: '' })
const mailOutcome = ref<MailReviewOutcome | null>(null)
const mailVerified = ref(false)
const retryFormRef = ref<FormInst | null>(null)
const retryError = ref('')
const historyTaskId = ref<number | null>(null)
const historyOpen = ref(false)
const historyLoading = ref(false)
const historyError = ref('')
const history = ref<PaymentTaskMailReviewHistory | null>(null)
let historyVersion = 0
let historyRequestedPage = 0
let loadVersion = 0

const sourceOrderNo = computed(() => typeof route.query.order_no === 'string' ? route.query.order_no : '')
function parseRouteId(value: unknown): string {
  if (typeof value !== 'string' || !/^[1-9]\d{0,18}$/.test(value)) return ''
  return value.length < 19 || value <= '9223372036854775807' ? value : ''
}
const sourceOrderId = computed(() => parseRouteId(route.query.order_id))
const sourceTaskId = computed(() => parseRouteId(route.query.task_id))
const resolvingInventory = computed(() => retryTask.value?.event_type === 'PAYMENT_INVENTORY_REVIEW')
const restoringAlipay = computed(() => retryTask.value?.alipay_refund_rejection?.can_restore_fulfillment === true)
const reviewingMail = computed(() => retryTask.value?.mail_review ?? null)
const reasonLimit = computed(() => reviewingMail.value ? 160 : 200)
const reasonConstraint = computed(() => reviewingMail.value
  ? '必填，去除首尾空白后为 1–160 个字符，不能仅填写空格。'
  : '必填，去除首尾空白后为 1–200 个字符，不能仅填写空格。')
const actionLabel = computed(() => {
  if (restoringAlipay.value) return '核查并恢复履约'
  if (reviewingMail.value && mailOutcome.value === 'REQUEUE_CONFIRMED_NOT_SENT') return '确认重排'
  if (resolvingInventory.value || reviewingMail.value) return '确认结案'
  return '确认重试'
})
const mailOutcomes = computed<Array<{ label: string; value: MailReviewOutcome }>>(() => {
  const options: Array<{ label: string; value: MailReviewOutcome }> = [
    { label: '已核实邮件已发送', value: 'DELIVERY_CONFIRMED' },
    { label: '已通过人工渠道通知客户', value: 'MANUALLY_NOTIFIED' },
    { label: '登记核查结论并结案', value: 'CLOSED_WITHOUT_SENDING' },
  ]
  if (reviewingMail.value?.can_requeue) {
    options.push({ label: '已核实未发送，使用原退款快照重排', value: 'REQUEUE_CONFIRMED_NOT_SENT' })
  }
  return options
})
const CARRIER_CUSTODY_ERROR = 'PAYMENT_INVENTORY_CARRIER_CUSTODY_UNCONFIRMED'
const inventoryOperationLabels: Record<string, string> = {
  RESTOCK: '回补库存',
  INCREMENT_SALES: '增加销量',
  DECREMENT_SALES: '扣减销量',
}
const pageCount = computed(() => Math.max(1, Math.ceil(pagination.total / pagination.pageSize)))
const historyPageCount = computed(() => history.value ? Math.ceil(history.value.total / history.value.size) : 0)
const mailHistoryLabels: Record<MailReviewOutcome, string> = {
  DELIVERY_CONFIRMED: '已核实邮件已发送',
  MANUALLY_NOTIFIED: '已通过人工渠道通知客户',
  CLOSED_WITHOUT_SENDING: '未发送，登记核查结论并结案',
  REQUEUE_CONFIRMED_NOT_SENT: '已核实未发送，使用原退款快照重排',
}
const mailTaskTypes = new Set(['PAID', 'REFUND_REQUESTED_NOTICE', 'REFUND_CONFIRMED', 'SHIPMENT_DISPATCHED'])
const statusOptions: Array<{ label: string; value: PaymentTaskStatus }> = [
  { label: '待人工处理（NEEDS_REPLAY）', value: 'NEEDS_REPLAY' },
  { label: '已停止重试（DEAD）', value: 'DEAD' },
  { label: '等待处理（PENDING）', value: 'PENDING' },
  { label: '已投递（SENT）', value: 'SENT' },
  { label: '已完成（ACKNOWLEDGED）', value: 'ACKNOWLEDGED' },
]
const retryRules: FormRules = {
  reason: [{
    required: true,
    validator: (_rule, value: string) => {
      const length = (value || '').trim().length
      return length >= 1 && length <= reasonLimit.value
    },
    message: () => reasonConstraint.value,
    trigger: ['blur', 'input'],
  }],
}

function errorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const value = error as { statusMessage?: string; message?: string }
    return value.statusMessage || value.message || '请求失败，请稍后重试'
  }
  return '请求失败，请稍后重试'
}

function canRetryTask(task: PaymentTask): boolean {
  return !task.replay_block_reason && task.last_error_code !== CARRIER_CUSTODY_ERROR
    && task.event_type !== 'PAYMENT_INVENTORY_REVIEW' && task.event_type !== 'PAYMENT_DISPUTE'
    && task.event_type !== 'ALIPAY_REFUND_REJECTED'
    && (task.status === 'NEEDS_REPLAY' || task.status === 'DEAD')
}

function paymentTaskLabel(eventType: string): string {
  switch (eventType) {
    case 'PAID': return '付款确认邮件'
    case 'REFUND_REQUESTED_NOTICE': return '退款申请邮件'
    case 'REFUND_CONFIRMED': return '退款确认邮件'
    case 'SHIPMENT_DISPATCHED': return '发货邮件'
    case 'PAYMENT_INVENTORY_REVIEW': return '库存核查'
    case 'PAYMENT_DISPUTE': return 'Stripe 支付争议'
    case 'ALIPAY_REFUND_REJECTED': return '支付宝退款拒绝'
    default: return eventType
  }
}

function canResolveTask(task: PaymentTask): boolean {
  return task.can_resolve_inventory_review === true
}

function canActOnTask(task: PaymentTask): boolean {
  return canRetryTask(task) || canResolveTask(task) || !!task.mail_review
    || task.alipay_refund_rejection?.can_restore_fulfillment === true
}

function inventoryReviewGuidance(task: PaymentTask): string {
  if (task.last_error_code === CARRIER_CUSTODY_ERROR) {
    return '承运商交回情况尚未确认。请核对对应 SKU 和数量，确认货品实际在库后再进行库存调账，随后填写核查结果和处理记录并结案。'
  }
  return '请先核查订单与实际库存，并完成所需调整。填写处理结果后关闭任务。'
}

function statusTagType(value: PaymentTaskStatus): TagProps['type'] {
  if (value === 'DEAD') return 'error'
  if (value === 'NEEDS_REPLAY') return 'warning'
  if (value === 'ACKNOWLEDGED') return 'success'
  return 'info'
}

async function loadTasks(): Promise<void> {
  const version = ++loadVersion
  loading.value = true
  listError.value = ''
  summaryError.value = ''
  const query: PaymentTaskQuery = { page: pagination.page - 1, size: pagination.pageSize }
  if (status.value) query.status = status.value
  if (sourceOrderId.value) query.order_id = sourceOrderId.value
  if (sourceTaskId.value) query.task_id = sourceTaskId.value

  try {
    const [listResult, summaryResult] = await Promise.allSettled([api.list(query), api.summary()])
    if (version !== loadVersion) return

    if (summaryResult.status === 'fulfilled') {
      summary.value = summaryResult.value
    } else {
      summary.value = null
      summaryError.value = `加载任务统计失败：${errorMessage(summaryResult.reason)}`
    }
    if (listResult.status === 'rejected') {
      tasks.value = []
      pagination.total = 0
      listError.value = `加载支付任务失败：${errorMessage(listResult.reason)}`
      return
    }
    const data = listResult.value
    pagination.total = data.total
    pagination.pageSize = data.size
    if (data.page + 1 > pageCount.value) {
      pagination.page = pageCount.value
      await loadTasks()
      return
    }
    pagination.page = data.page + 1
    tasks.value = data.items
  } finally {
    if (version === loadVersion) loading.value = false
  }
}

async function changeStatus(value: PaymentTaskStatus | null) {
  status.value = value
  pagination.page = 1
  await loadTasks()
}

async function changePage(page: number) {
  pagination.page = page
  await loadTasks()
}

async function changePageSize(size: number) {
  pagination.pageSize = size
  pagination.page = 1
  await loadTasks()
}

async function loadMailReviewHistory(page = historyRequestedPage) {
  const taskId = historyTaskId.value
  if (taskId == null) return
  historyRequestedPage = page
  const version = ++historyVersion
  historyLoading.value = true
  historyError.value = ''
  try {
    const result = await api.mailReviewHistory(taskId, page)
    if (version === historyVersion) history.value = result
  } catch (error) {
    if (version === historyVersion) historyError.value = errorMessage(error)
  } finally {
    if (version === historyVersion) historyLoading.value = false
  }
}

async function openMailReviewHistory(taskId: number) {
  historyTaskId.value = taskId
  history.value = null
  historyOpen.value = true
  await loadMailReviewHistory(0)
}

function openRetry(task: PaymentTask) {
  if (!canActOnTask(task) || retryLoading.value) return
  retryTask.value = task
  retryForm.reason = ''
  mailOutcome.value = null
  mailVerified.value = false
  retryError.value = ''
  retryFormRef.value?.restoreValidation()
  retryOpen.value = true
}

async function submitRetry() {
  if (retryLoading.value) return
  const task = retryTask.value
  if (!task || !canActOnTask(task)) {
    retryError.value = '任务状态已变更，请刷新列表后核查'
    return
  }
  const reason = retryForm.reason.trim()
  if (reason.length < 1 || reason.length > reasonLimit.value) {
    retryError.value = reasonConstraint.value
    await retryFormRef.value?.validate().catch(() => {})
    return
  }

  retryLoading.value = true
  retryError.value = ''
  try {
    try {
      await retryFormRef.value?.validate()
    } catch {
      return
    }
    if (task.mail_review) {
      const outcome = mailOutcome.value
      if (!outcome || !mailOutcomes.value.some(option => option.value === outcome) || !mailVerified.value) {
        retryError.value = '请选择核查结果并确认已核对外部记录。'
        return
      }
      const result = await api.reviewMail(task.id, outcome, task.mail_review.version, mailVerified.value, reason)
      message.success(result.status === 'PENDING' ? `邮件任务 #${result.id} 已重新排队` : `邮件任务 #${result.id} 已结案`)
    } else if (restoringAlipay.value) {
      const result = await api.restoreAlipayFulfillment(task.id, reason)
      message.success(`支付宝退款拒绝任务 #${result.id} 已核查，订单已恢复履约`)
    } else if (resolvingInventory.value) {
      const result = await api.resolve(task.id, reason)
      Object.assign(task, {
        status: result.status,
        can_resolve_inventory_review: false,
        resolved_at: result.resolved_at,
        resolved_by: result.resolved_by,
      })
      message.success(`库存核查任务 #${result.id} 已结案`)
    } else {
      const result = await api.retry(task.id, reason)
      Object.assign(task, {
        status: result.status,
        attempts: result.attempts,
        last_replayed_at: result.replayed_at,
        last_replayed_by: result.replayed_by,
      })
      message.success(`任务 #${result.id} 已安排重试，请刷新查看处理结果`)
    }
    retryOpen.value = false
    retryForm.reason = ''
    await loadTasks()
  } catch (error) {
    retryError.value = `${actionLabel.value}失败：${errorMessage(error)}`
  } finally {
    retryLoading.value = false
  }
}

const columns: DataTableColumns<PaymentTask> = [
  { title: '任务 ID', key: 'id', width: 95, fixed: 'left' },
  {
    title: '关联对象',
    key: 'aggregate_id',
    width: 180,
    render: row => row.inventory_review?.order_no || `${row.aggregate_type} #${row.aggregate_id}`,
  },
  {
    title: '任务类型',
    key: 'event_type',
    width: 245,
    ellipsis: { tooltip: true },
    render: row => paymentTaskLabel(row.event_type),
  },
  {
    title: '核查与处理记录',
    key: 'review',
    width: 420,
    render: row => {
      const inventory = row.inventory_review
      const alipay = row.alipay_refund_rejection
      if (alipay) {
        return h('div', [
          h('div', `商户退款号 ${alipay.refund_attempt_key} · ${alipay.channel_code}`),
          alipay.resolution_reason && h('div', alipay.resolution_reason),
          row.resolved_at && h('div', `处理时间 ${row.resolved_at} · 管理员 ID ${row.resolved_by ?? '—'}`),
        ])
      }
      if (row.event_type === 'PAYMENT_INVENTORY_REVIEW') {
        return h('div', [
          inventory ? h('div', `${inventoryOperationLabels[inventory.operation] ?? inventory.operation} × ${inventory.quantity} · SKU ID ${inventory.variant_id}`) : null,
          inventory ? h('div', `订单 ID ${inventory.order_id} · 订单行 ID ${inventory.order_item_id ?? '—'}`) : null,
          canResolveTask(row) && row.last_error_code === CARRIER_CUSTODY_ERROR ? h('div', inventoryReviewGuidance(row)) : null,
          row.resolved_at || row.resolved_by != null
            ? h('div', `处理时间 ${row.resolved_at ?? '—'} · 管理员 ID ${row.resolved_by ?? '—'}`)
            : null,
        ])
      }
      const dispute = row.dispute
      if (dispute) {
        return h('div', [
          h('div', `${dispute.dispute_id} · ${dispute.provider_status} · ${dispute.amount} ${dispute.currency.toUpperCase()}`),
          dispute.reason && h('div', `争议原因 ${dispute.reason}`),
          dispute.respond_by && h('div', `提交证据截止 ${dispute.respond_by}`),
        ])
      }
      if (row.mail_review_closed) {
        return h('div', [
          h('div', `处理时间 ${row.resolved_at ?? '—'} · 管理员 ID ${row.resolved_by ?? '—'}`),
          h(NButton, { text: true, type: 'primary', onClick: () => openMailReviewHistory(row.id) },
            { default: () => '查看邮件核查记录' }),
        ])
      }
      if (mailTaskTypes.has(row.event_type) && row.last_replayed_by != null) {
        return h('div', [
          row.replay_block_reason && h('div', row.replay_block_reason),
          h(NButton, { text: true, type: 'primary', onClick: () => openMailReviewHistory(row.id) },
            { default: () => '查看邮件处理记录' }),
        ])
      }
      if (row.replay_block_reason) return row.replay_block_reason
      return '—'
    },
  },
  {
    title: '状态',
    key: 'status',
    width: 235,
    render: row => h(
      NTag,
      { size: 'small', type: row.replay_block_reason || canResolveTask(row) ? 'warning' : statusTagType(row.status), bordered: false },
      { default: () => {
        if (canResolveTask(row)) return '待库存核查'
        if (row.event_type === 'PAYMENT_INVENTORY_REVIEW' && row.resolved_at && row.resolved_by != null) return '库存核查已结案'
        if (row.mail_review_closed) return '邮件核查已结案'
        if (row.alipay_refund_rejection?.can_restore_fulfillment) return '待核查支付宝退款'
        if (row.event_type === 'ALIPAY_REFUND_REJECTED' && row.resolved_at) return '已核查并恢复履约'
        if (row.replay_block_reason) return '邮件通知需人工核对'
        if (row.event_type === 'PAYMENT_DISPUTE') {
          if (row.status === 'NEEDS_REPLAY') return '争议处理中 · 履约暂停'
          if (row.status === 'ACKNOWLEDGED') return '争议已结案'
        }
        return statusOptions.find(option => option.value === row.status)?.label ?? row.status
      } },
    ),
  },
  { title: '已尝试次数', key: 'attempts', width: 100 },
  { title: '创建时间', key: 'created_at', width: 225, render: row => row.created_at || '—' },
  { title: '下次尝试时间', key: 'next_attempt_at', width: 225, render: row => row.next_attempt_at || '—' },
  { title: '最近错误码', key: 'last_error_code', width: 230, render: row => row.last_error_code || '—' },
  { title: '上次重试时间', key: 'last_replayed_at', width: 225, render: row => row.last_replayed_at || '—' },
  { title: '重试管理员 ID', key: 'last_replayed_by', width: 135, render: row => row.last_replayed_by ?? '—' },
  {
    title: '操作',
    key: 'actions',
    width: 195,
    fixed: 'right',
    render: row => {
      if (row.event_type === 'PAYMENT_DISPUTE') {
        return row.status === 'NEEDS_REPLAY' ? '前往 Stripe Dashboard 提交证据' : '在 Stripe Dashboard 查看'
      }
      if (!canActOnTask(row)) return '—'
      return h(
        NButton,
        {
          size: 'small',
          secondary: true,
          type: 'warning',
          disabled: loading.value || retryLoading.value,
          onClick: () => openRetry(row),
        },
        { default: () => row.alipay_refund_rejection?.can_restore_fulfillment ? '处理退款拒绝'
          : row.mail_review ? '处理邮件核查' : canResolveTask(row) ? '处理库存核查' : '重试任务' },
      )
    },
  },
]

onMounted(() => { void loadTasks() })
watch([sourceOrderId, sourceTaskId], ([, taskId], [, previousTaskId]) => {
  if (taskId !== previousTaskId) status.value = null
  pagination.page = 1
  tasks.value = []
  void loadTasks()
})
</script>

<template>
  <NSpace vertical :size="12">
    <div class="page-heading">
      <div>
        <h2>支付任务</h2>
        <NText depth="3">核查收退款、库存差异、Stripe 支付争议和邮件投递。</NText>
      </div>
      <NSpace>
        <NButton @click="navigateTo({ path: '/orders', query: sourceOrderNo ? { order_no: sourceOrderNo } : {} })">
          <template #icon><ArrowLeft :size="16" /></template>
          返回订单
        </NButton>
        <NButton :loading="loading" :disabled="retryLoading" @click="loadTasks">
          <template #icon><RefreshCw :size="16" /></template>
          刷新
        </NButton>
      </NSpace>
    </div>

    <NAlert v-if="sourceOrderId" type="info" :bordered="false" title="按订单筛选">
      {{ sourceOrderNo ? `${sourceOrderNo}（订单 ID ${sourceOrderId}）` : `订单 ID ${sourceOrderId}` }}
      <NButton text type="primary" class="clear-order-filter" @click="navigateTo('/payment-tasks')">查看全站任务</NButton>
    </NAlert>
    <NAlert v-if="sourceTaskId" type="info" :bordered="false" :title="`支付任务 #${sourceTaskId}`">
      <NButton text type="primary" @click="navigateTo('/payment-tasks')">查看全站任务</NButton>
    </NAlert>
    <NAlert v-if="summaryError" type="error" :bordered="false">{{ summaryError }}</NAlert>
    <NText depth="3">全站任务统计</NText>
    <NGrid cols="1 s:2 m:5" :x-gap="12" :y-gap="12" responsive="screen">
      <NGridItem>
        <NCard size="small" :bordered="false"><NStatistic label="待处理" :value="summary?.pending ?? '—'" /></NCard>
      </NGridItem>
      <NGridItem>
        <NCard size="small" :bordered="false"><NStatistic label="待人工处理及停止重试" :value="summary?.failed ?? '—'" /></NCard>
      </NGridItem>
      <NGridItem>
        <NCard size="small" :bordered="false"><NStatistic label="待人工处理" :value="summary?.needs_replay ?? '—'" /></NCard>
      </NGridItem>
      <NGridItem>
        <NCard size="small" :bordered="false"><NStatistic label="已停止重试" :value="summary?.dead ?? '—'" /></NCard>
      </NGridItem>
      <NGridItem>
        <NCard size="small" :bordered="false"><NStatistic label="待库存核查" :value="summary?.inventory_review ?? '—'" /></NCard>
      </NGridItem>
    </NGrid>

    <NCard size="small" :bordered="false">
      <NFormItem label="任务状态">
        <div class="field-stack status-filter">
          <NSelect
            :value="status"
            :options="statusOptions"
            clearable
            :disabled="loading || retryLoading"
            :placeholder="sourceTaskId ? '全部状态' : '待人工处理和已停止重试'"
            @update:value="changeStatus"
          />
          <NText depth="3" class="field-hint">{{ sourceTaskId
            ? '留空显示该任务的当前状态。'
            : '留空显示待人工处理和已停止重试的任务，包括未结案的历史库存核查。' }}</NText>
        </div>
      </NFormItem>
      <NAlert v-if="listError" type="error" :bordered="false" class="list-error">{{ listError }}</NAlert>
      <NDataTable
        :columns="columns"
        :data="tasks"
        :loading="loading"
        :pagination="false"
        :scroll-x="2570"
        :row-key="(row: PaymentTask) => row.id"
        size="small"
      >
        <template #empty>{{ listError ? '任务加载失败，请点击刷新重试' : sourceTaskId
          ? `当前筛选条件下找不到任务 #${sourceTaskId}` : '当前状态下没有支付任务' }}</template>
      </NDataTable>
      <div class="pagination-bar">
        <NText depth="3">共 {{ pagination.total }} 条</NText>
        <NPagination
          :page="pagination.page"
          :page-size="pagination.pageSize"
          :page-count="pageCount"
          :page-sizes="[20, 50, 100]"
          show-size-picker
          :disabled="loading || retryLoading"
          @update:page="changePage"
          @update:page-size="changePageSize"
        />
      </div>
    </NCard>

    <NModal
      v-model:show="historyOpen"
      preset="card"
      :title="`邮件核查与处理记录 #${historyTaskId}`"
      :style="{ width: 'min(620px, calc(100vw - 32px))' }"
    >
      <NSpin :show="historyLoading">
        <NSpace vertical :size="12">
          <NAlert v-if="historyError" type="error" :bordered="false">
            加载邮件记录失败：{{ historyError }}
            <NButton text type="primary" @click="loadMailReviewHistory()">重试</NButton>
          </NAlert>
          <NEmpty v-else-if="!historyLoading && !history?.items.length" description="没有邮件核查或重试审计记录" />
          <NCard v-for="entry in history?.items ?? []" :key="entry.id" size="small">
            <NDescriptions label-placement="top" size="small" :column="2">
              <NDescriptionsItem label="核查结论">{{ entry.outcome ? mailHistoryLabels[entry.outcome] : '未记录核查结论' }}</NDescriptionsItem>
              <NDescriptionsItem label="处理时间">{{ entry.acted_at }}</NDescriptionsItem>
              <NDescriptionsItem label="管理员 ID">{{ entry.operator_id }}</NDescriptionsItem>
              <NDescriptionsItem label="处理前状态">{{ entry.previous_status }} · 已尝试 {{ entry.previous_attempts }} 次</NDescriptionsItem>
              <NDescriptionsItem label="处理依据" :span="2"><div class="history-reason">{{ entry.reason }}</div></NDescriptionsItem>
            </NDescriptions>
          </NCard>
          <NPagination
            v-if="history && historyPageCount > 1"
            :page="history.page + 1"
            :page-count="historyPageCount"
            :disabled="historyLoading"
            @update:page="(page: number) => loadMailReviewHistory(page - 1)"
          />
        </NSpace>
      </NSpin>
    </NModal>

    <NModal
      v-model:show="retryOpen"
      preset="card"
      :title="restoringAlipay ? '处理支付宝退款拒绝' : reviewingMail ? '处理邮件核查' : resolvingInventory ? '处理库存核查' : '重试支付任务'"
      :style="{ width: 'min(520px, calc(100vw - 32px))' }"
      :mask-closable="!retryLoading"
      :closable="!retryLoading"
      :close-on-esc="!retryLoading"
    >
      <NSpace v-if="retryTask" vertical :size="16">
        <NAlert v-if="reviewingMail" type="warning" :bordered="false">
          {{ retryTask.replay_block_reason }}
        </NAlert>
        <NAlert v-else-if="resolvingInventory" type="warning" :bordered="false">
          {{ inventoryReviewGuidance(retryTask) }}
        </NAlert>
        <NAlert v-else-if="restoringAlipay" type="warning" :bordered="false">
          后端会查询原退款号及实收。仅原已付款、库存仍保留且没有退款流水或其他资金冻结的订单可以恢复履约。
        </NAlert>
        <NAlert v-else type="warning" :bordered="false">
          重新安排任务 #{{ retryTask.id }}（{{ paymentTaskLabel(retryTask.event_type) }}）。
          请求成功表示任务已进入处理队列，支付或退款结果请在处理后核查。
        </NAlert>
        <NDescriptions :column="2" label-placement="top" size="small">
          <NDescriptionsItem label="任务 ID">{{ retryTask.id }}</NDescriptionsItem>
          <NDescriptionsItem label="关联对象">{{ retryTask.inventory_review?.order_no || `${retryTask.aggregate_type} #${retryTask.aggregate_id}` }}</NDescriptionsItem>
          <template v-if="retryTask.inventory_review">
            <NDescriptionsItem label="库存操作">{{ inventoryOperationLabels[retryTask.inventory_review.operation] ?? retryTask.inventory_review.operation }} × {{ retryTask.inventory_review.quantity }}</NDescriptionsItem>
            <NDescriptionsItem label="SKU ID">{{ retryTask.inventory_review.variant_id }}</NDescriptionsItem>
            <NDescriptionsItem label="订单行 ID">{{ retryTask.inventory_review.order_item_id ?? '—' }}</NDescriptionsItem>
          </template>
          <NDescriptionsItem v-else label="最近错误码">{{ retryTask.last_error_code || '—' }}</NDescriptionsItem>
          <NDescriptionsItem v-if="reviewingMail?.attempt_id" label="发件记录标识">{{ reviewingMail.attempt_id }}</NDescriptionsItem>
          <template v-if="reviewingMail?.refund_id">
            <NDescriptionsItem label="退款编号">{{ reviewingMail.refund_id }}</NDescriptionsItem>
            <NDescriptionsItem label="退款金额">{{ reviewingMail.refund_amount }} {{ reviewingMail.refund_currency }}</NDescriptionsItem>
            <NDescriptionsItem label="快照状态">{{ reviewingMail.refund_status }}</NDescriptionsItem>
          </template>
        </NDescriptions>
        <NForm ref="retryFormRef" :model="retryForm" :rules="retryRules">
          <NFormItem v-if="reviewingMail" label="核查结论" required>
            <div class="field-stack">
              <NSelect v-model:value="mailOutcome" :options="mailOutcomes" :disabled="retryLoading"
                placeholder="选择核查结论" @update:value="mailVerified = false" />
              <NText depth="3" class="field-hint">请对照邮件服务的发件记录。退款通知还需核对渠道退款记录。</NText>
            </div>
          </NFormItem>
          <NFormItem :label="restoringAlipay ? '资金核查依据' : reviewingMail ? '外部记录及处理依据' : resolvingInventory ? '库存处理说明' : '重试原因'" path="reason">
            <div class="field-stack">
              <NInput
                v-model:value="retryForm.reason"
                type="textarea"
                :maxlength="reasonLimit"
                show-count
                :disabled="retryLoading"
                :autosize="{ minRows: 3, maxRows: 6 }"
                :placeholder="restoringAlipay ? '填写支付宝交易编号及核查结论' : reviewingMail ? '填写邮件或渠道记录编号及核查结论' : resolvingInventory ? '填写核查结果及已完成的调整' : '填写已核查的问题及本次重试原因'"
              />
              <NText depth="3" class="field-hint">{{ reasonConstraint }}</NText>
              <NText v-if="!reviewingMail && retryTask && mailTaskTypes.has(retryTask.event_type)" depth="3" class="field-hint">
                邮件重试原因开头请勿使用系统核查标记，例如 [DELIVERY_CONFIRMED]。
              </NText>
            </div>
          </NFormItem>
          <NCheckbox v-if="reviewingMail && mailOutcome" v-model:checked="mailVerified" :disabled="retryLoading">
            {{ mailOutcome === 'REQUEUE_CONFIRMED_NOT_SENT'
              ? '已核对退款编号、金额和状态，并确认此前发件未获接收、已结束，且未通过人工渠道通知。'
              : '已核对外部记录，确认按所选结论结案。' }}
          </NCheckbox>
        </NForm>
        <NAlert v-if="retryError" type="error" :bordered="false">{{ retryError }}</NAlert>
      </NSpace>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="retryLoading" @click="retryOpen = false">取消</NButton>
          <NButton type="warning" :loading="retryLoading"
            :disabled="!retryTask || !canActOnTask(retryTask) || (!!reviewingMail && (!mailOutcome || !mailVerified))"
            @click="submitRetry">
            {{ actionLabel }}
          </NButton>
        </NSpace>
      </template>
    </NModal>
  </NSpace>
</template>

<style scoped>
.history-reason {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.page-heading,
.pagination-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.page-heading h2 {
  margin: 0 0 4px;
  font-size: 22px;
}

.field-stack {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.status-filter {
  max-width: 480px;
}

.field-hint {
  font-size: 12px;
}

.list-error {
  margin-bottom: 12px;
}

.clear-order-filter {
  margin-inline-start: 12px;
}

.pagination-bar {
  margin-top: 16px;
  flex-wrap: wrap;
}

@media (max-width: 640px) {
  .page-heading {
    align-items: flex-start;
    flex-direction: column;
  }
}
</style>
