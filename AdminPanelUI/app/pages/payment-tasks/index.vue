<script setup lang="ts">
import { ArrowLeft, RefreshCw } from '@lucide/vue'
import { computed, h, onMounted, reactive, ref, watch } from 'vue'
import type { DataTableColumns, FormInst, FormRules, TagProps } from 'naive-ui'
import { NButton, NTag, useMessage } from 'naive-ui'
import type { PaymentTask, PaymentTaskQuery, PaymentTaskStatus, PaymentTaskSummary } from '~/types/payment-task'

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
const retryFormRef = ref<FormInst | null>(null)
const retryError = ref('')
let loadVersion = 0

const sourceOrderNo = computed(() => typeof route.query.order_no === 'string' ? route.query.order_no : '')
const sourceOrderId = computed(() => {
  const value = route.query.order_id
  if (typeof value !== 'string' || !/^[1-9]\d{0,18}$/.test(value)) return ''
  return value.length < 19 || value <= '9223372036854775807' ? value : ''
})
const resolvingInventory = computed(() => retryTask.value?.event_type === 'PAYMENT_INVENTORY_REVIEW')
const actionLabel = computed(() => resolvingInventory.value ? '确认处理' : '重试')
const CARRIER_CUSTODY_ERROR = 'PAYMENT_INVENTORY_CARRIER_CUSTODY_UNCONFIRMED'
const inventoryOperationLabels: Record<string, string> = {
  RESTOCK: '回补库存',
  INCREMENT_SALES: '增加销量',
  DECREMENT_SALES: '扣减销量',
}
const pageCount = computed(() => Math.max(1, Math.ceil(pagination.total / pagination.pageSize)))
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
      return length >= 1 && length <= 200
    },
    message: '原因必填，去除首尾空白后须为 1–200 个字符，不能仅填写空格',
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
  return task.last_error_code !== CARRIER_CUSTODY_ERROR
    && task.event_type !== 'PAYMENT_INVENTORY_REVIEW' && task.event_type !== 'PAYMENT_DISPUTE'
    && (task.status === 'NEEDS_REPLAY' || task.status === 'DEAD')
}

function canResolveTask(task: PaymentTask): boolean {
  return task.event_type === 'PAYMENT_INVENTORY_REVIEW' && task.status === 'NEEDS_REPLAY'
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

function openRetry(task: PaymentTask) {
  if ((!canRetryTask(task) && !canResolveTask(task)) || retryLoading.value) return
  retryTask.value = task
  retryForm.reason = ''
  retryError.value = ''
  retryFormRef.value?.restoreValidation()
  retryOpen.value = true
}

async function submitRetry() {
  if (retryLoading.value) return
  const task = retryTask.value
  if (!task || (!canRetryTask(task) && !canResolveTask(task))) {
    retryError.value = '任务状态已变更，请刷新列表后核查'
    return
  }
  const reason = retryForm.reason.trim()
  if (reason.length < 1 || reason.length > 200) {
    retryError.value = '原因必填，去除首尾空白后须为 1–200 个字符，不能仅填写空格'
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
    if (resolvingInventory.value) {
      const result = await api.resolve(task.id, reason)
      Object.assign(task, { status: result.status, resolved_at: result.resolved_at, resolved_by: result.resolved_by })
      message.success(`库存核查任务 #${result.id} 已确认处理`)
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
    render: row => row.event_type === 'PAYMENT_INVENTORY_REVIEW' ? '库存核查'
      : row.event_type === 'PAYMENT_DISPUTE' ? 'Stripe 支付争议' : row.event_type,
  },
  {
    title: '核查与处理记录',
    key: 'review',
    width: 420,
    render: row => {
      const inventory = row.inventory_review
      if (inventory) {
        return h('div', [
          h('div', `${inventoryOperationLabels[inventory.operation] ?? inventory.operation} × ${inventory.quantity} · SKU ID ${inventory.variant_id}`),
          h('div', `订单 ID ${inventory.order_id} · 订单行 ID ${inventory.order_item_id ?? '—'}`),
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
      return '—'
    },
  },
  {
    title: '状态',
    key: 'status',
    width: 235,
    render: row => h(
      NTag,
      { size: 'small', type: statusTagType(row.status), bordered: false },
      { default: () => {
        if (canResolveTask(row)) return '待库存核查'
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
      if (!canRetryTask(row) && !canResolveTask(row)) return '—'
      return h(
        NButton,
        {
          size: 'small',
          secondary: true,
          type: 'warning',
          disabled: loading.value || retryLoading.value,
          onClick: () => openRetry(row),
        },
        { default: () => canResolveTask(row) ? '处理库存核查' : '重试任务' },
      )
    },
  },
]

onMounted(() => { void loadTasks() })
watch(sourceOrderId, () => {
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
        <NText depth="3">核查收退款任务、库存差异和 Stripe 支付争议。</NText>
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
            placeholder="待人工处理和已停止重试"
            @update:value="changeStatus"
          />
          <NText depth="3" class="field-hint">留空显示 NEEDS_REPLAY 和 DEAD。</NText>
        </div>
      </NFormItem>
      <NAlert v-if="listError" type="error" :bordered="false" class="list-error">{{ listError }}</NAlert>
      <NDataTable
        :columns="columns"
        :data="tasks"
        :loading="loading"
        :pagination="false"
        :scroll-x="2570"
        :row-key="row => row.id"
        size="small"
      >
        <template #empty>{{ listError ? '任务加载失败，请点击刷新重试' : '当前状态下没有支付任务' }}</template>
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
      v-model:show="retryOpen"
      preset="card"
      :title="resolvingInventory ? '处理库存核查' : '重试支付任务'"
      :style="{ width: 'min(520px, calc(100vw - 32px))' }"
      :mask-closable="!retryLoading"
      :closable="!retryLoading"
      :close-on-esc="!retryLoading"
    >
      <NSpace v-if="retryTask" vertical :size="16">
        <NAlert v-if="resolvingInventory" type="warning" :bordered="false">
          {{ inventoryReviewGuidance(retryTask) }}
        </NAlert>
        <NAlert v-else type="warning" :bordered="false">
          重新安排任务 #{{ retryTask.id }}（{{ retryTask.event_type }}）。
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
        </NDescriptions>
        <NForm ref="retryFormRef" :model="retryForm" :rules="retryRules">
          <NFormItem :label="resolvingInventory ? '库存处理说明' : '重试原因'" path="reason">
            <div class="field-stack">
              <NInput
                v-model:value="retryForm.reason"
                type="textarea"
                maxlength="200"
                show-count
                :disabled="retryLoading"
                :autosize="{ minRows: 3, maxRows: 6 }"
                :placeholder="resolvingInventory ? '填写核查结果及已完成的调整' : '填写已核查的问题及本次重试原因'"
              />
              <NText depth="3" class="field-hint">必填，去除首尾空白后为 1–200 个字符，不能仅填写空格。</NText>
            </div>
          </NFormItem>
        </NForm>
        <NAlert v-if="retryError" type="error" :bordered="false">{{ retryError }}</NAlert>
      </NSpace>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="retryLoading" @click="retryOpen = false">取消</NButton>
          <NButton type="warning" :loading="retryLoading" :disabled="!retryTask || (!canRetryTask(retryTask) && !canResolveTask(retryTask))" @click="submitRetry">
            {{ resolvingInventory ? actionLabel : '确认重试' }}
          </NButton>
        </NSpace>
      </template>
    </NModal>
  </NSpace>
</template>

<style scoped>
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
