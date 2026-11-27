<script setup lang="ts">
import { computed, h, onMounted, onScopeDispose, reactive, ref, watch } from 'vue'
import type { DataTableColumns, TagProps } from 'naive-ui'
import { NButton, NTag, useMessage } from 'naive-ui'
import {
  SUPPORT_SERVICE_TYPE_OPTIONS,
  SUPPORT_TICKET_PRIORITY_OPTIONS,
  SUPPORT_TICKET_STATUS_OPTIONS,
} from '~/composables/useSupportTicketApi'
import type {
  SupportServiceType,
  SupportTicketAssignmentFilter,
  SupportTicketListItem,
  SupportTicketListQuery,
  SupportTicketPriority,
  SupportTicketStatus,
} from '~/types/support-ticket'
import { supportTicketErrorMessage } from '~/utils/support-ticket'

definePageMeta({ layout: 'default' })

const api = useSupportTicketApi()
const route = useRoute()
const router = useRouter()
const message = useMessage()
const loading = ref(false)
const tickets = ref<SupportTicketListItem[]>([])
const selectedTicketId = ref<number | null>(null)
const detailOpen = ref(false)
const isSupport = computed(() => api.actor.value?.role === 'SUPPORT')
const supportQueue = ref<'CLAIMABLE' | 'MINE'>('CLAIMABLE')
const activeOnly = computed(() => !isSupport.value && route.query.active_only === '1')
const assignmentOptions = [
  { label: '分配给我', value: 'MINE' },
  { label: '未分配', value: 'UNASSIGNED' },
]
const statusOptions = computed(() => SUPPORT_TICKET_STATUS_OPTIONS.filter(option => {
  if (activeOnly.value) return option.value === 'OPEN' || option.value === 'IN_PROGRESS'
  if (isSupport.value && supportQueue.value === 'CLAIMABLE') return option.value !== 'CLOSED'
  return true
}))
let requestSequence = 0
let mounted = false

const filters = reactive<{
  status: SupportTicketStatus | null
  serviceType: SupportServiceType | null
  priority: SupportTicketPriority | null
  customerUsername: string
  orderNo: string
  assignment: SupportTicketAssignmentFilter | null
}>({
  status: null,
  serviceType: null,
  priority: null,
  customerUsername: '',
  orderNo: '',
  assignment: null,
})
const appliedFilters = reactive({ ...filters })

const pagination = reactive({
  page: 1,
  pageSize: 25,
  pageCount: 1,
})

const pageSizeOptions = [10, 25, 50, 100]
const resultSummary = computed(() => {
  if (loading.value) return '正在加载工单…'
  if (tickets.value.length === 0) return '当前条件下没有工单'
  return `第 ${pagination.page} / ${pagination.pageCount} 页，本页 ${tickets.value.length} 条`
})

function statusLabel(status: SupportTicketStatus): string {
  return SUPPORT_TICKET_STATUS_OPTIONS.find(option => option.value === status)?.label ?? status
}

function statusTagType(status: SupportTicketStatus): TagProps['type'] {
  const types: Record<SupportTicketStatus, TagProps['type']> = {
    OPEN: 'warning',
    IN_PROGRESS: 'info',
    RESOLVED: 'success',
    CLOSED: 'default',
  }
  return types[status]
}

function priorityLabel(priority: SupportTicketPriority): string {
  return SUPPORT_TICKET_PRIORITY_OPTIONS.find(option => option.value === priority)?.label ?? priority
}

function priorityTagType(priority: SupportTicketPriority): TagProps['type'] {
  const types: Record<SupportTicketPriority, TagProps['type']> = {
    LOW: 'default',
    MEDIUM: 'warning',
    HIGH: 'error',
  }
  return types[priority]
}

function serviceTypeLabel(serviceType: SupportServiceType): string {
  return SUPPORT_SERVICE_TYPE_OPTIONS.find(option => option.value === serviceType)?.label ?? serviceType
}

function formatDate(value: string | null): string {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return date.toLocaleString('zh-CN', { hour12: false })
}

async function loadTickets() {
  const actor = api.actor.value
  if (!actor || !mounted) return

  const sequence = ++requestSequence
  const query: SupportTicketListQuery = {
    page: pagination.page,
    size: pagination.pageSize,
    status: appliedFilters.status ?? undefined,
    service_type: appliedFilters.serviceType ?? undefined,
    priority: appliedFilters.priority ?? undefined,
    customer_username: appliedFilters.customerUsername.trim() || undefined,
    order_no: appliedFilters.orderNo.trim() || undefined,
    assignment: isSupport.value ? supportQueue.value : appliedFilters.assignment ?? undefined,
    active_only: activeOnly.value ? true : undefined,
  }
  loading.value = true
  try {
    while (true) {
      const data = await api.list(query, actor.id)
      if (sequence !== requestSequence) return
      const pageCount = Math.max(data.pagination.count, 1)
      if (query.page > pageCount) {
        query.page = pageCount
        continue
      }
      tickets.value = data.list
      pagination.page = query.page
      pagination.pageCount = pageCount
      break
    }
  } catch (error) {
    if (sequence !== requestSequence) return
    message.error(`加载工单列表失败：${supportTicketErrorMessage(error)}`)
  } finally {
    if (sequence === requestSequence) loading.value = false
  }
}

async function searchTickets() {
  Object.assign(appliedFilters, filters)
  pagination.page = 1
  await loadTickets()
}

async function resetFilters() {
  filters.status = null
  filters.serviceType = null
  filters.priority = null
  filters.customerUsername = ''
  filters.orderNo = ''
  filters.assignment = null
  await searchTickets()
}

function changeActiveOnly(value: boolean) {
  void router.replace({ query: { ...route.query, active_only: value ? '1' : undefined } })
}

function changeSupportQueue(queue: 'CLAIMABLE' | 'MINE') {
  if (supportQueue.value === queue) return
  supportQueue.value = queue
  if (!statusOptions.value.some(option => option.value === filters.status)) filters.status = null
  if (!statusOptions.value.some(option => option.value === appliedFilters.status)) appliedFilters.status = null
  pagination.page = 1
  tickets.value = []
  void loadTickets()
}

async function changePage(page: number) {
  pagination.page = page
  await loadTickets()
}

async function changePageSize(pageSize: number) {
  pagination.pageSize = pageSize
  pagination.page = 1
  await loadTickets()
}

function openDetail(ticketId: number) {
  selectedTicketId.value = ticketId
  detailOpen.value = true
  if (route.query.ticket_id !== String(ticketId)) {
    void router.replace({ query: { ...route.query, ticket_id: String(ticketId) } })
  }
}

function changeDetailOpen(visible: boolean) {
  detailOpen.value = visible
  if (visible) return
  selectedTicketId.value = null
  if (route.query.ticket_id !== undefined) {
    void router.replace({ query: { ...route.query, ticket_id: undefined } })
  }
}

const columns: DataTableColumns<SupportTicketListItem> = [
  {
    title: '工单号',
    key: 'id',
    width: 92,
    render: row => h(
      NButton,
      { text: true, type: 'primary', onClick: () => openDetail(row.id) },
      { default: () => `#${row.id}` },
    ),
  },
  {
    title: '主题',
    key: 'subject',
    minWidth: 220,
    ellipsis: { tooltip: true },
  },
  {
    title: '客户用户名',
    key: 'customer_username',
    width: 140,
  },
  {
    title: '服务类型',
    key: 'service_type',
    width: 110,
    render: row => serviceTypeLabel(row.service_type),
  },
  {
    title: '优先级',
    key: 'priority',
    width: 90,
    render: row => h(
      NTag,
      { size: 'small', type: priorityTagType(row.priority), bordered: false },
      { default: () => priorityLabel(row.priority) },
    ),
  },
  {
    title: '状态',
    key: 'status',
    width: 100,
    render: row => h(
      NTag,
      { size: 'small', type: statusTagType(row.status) },
      { default: () => statusLabel(row.status) },
    ),
  },
  {
    title: '订单号',
    key: 'order_no',
    width: 170,
    ellipsis: { tooltip: true },
    render: row => row.order_no || '-',
  },
  {
    title: '处理人',
    key: 'handled_by_username',
    width: 120,
    render: row => row.handled_by_username ?? '-',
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
    width: 100,
    fixed: 'right',
    render: row => h(
      NButton,
      { size: 'small', tertiary: true, type: 'primary', onClick: () => openDetail(row.id) },
      { default: () => isSupport.value ? '查看' : '查看处理' },
    ),
  },
]

onMounted(() => {
  mounted = true
  void loadTickets()
})

watch(() => route.query.ticket_id, (param) => {
  const id = typeof param === 'string' && /^\d+$/.test(param) ? Number(param) : 0
  selectedTicketId.value = Number.isSafeInteger(id) && id > 0 ? id : null
  detailOpen.value = selectedTicketId.value !== null
}, { immediate: true })

watch([() => api.actor.value?.id, () => api.actor.value?.role], () => {
  requestSequence++
  loading.value = false
  tickets.value = []
  changeDetailOpen(false)
  supportQueue.value = 'CLAIMABLE'
  pagination.pageCount = 1
  void resetFilters()
}, { flush: 'sync' })

watch(() => route.query.active_only, () => {
  if (isSupport.value) return
  if (filters.status && !statusOptions.value.some(option => option.value === filters.status)) {
    filters.status = null
  }
  if (appliedFilters.status && !statusOptions.value.some(option => option.value === appliedFilters.status)) {
    appliedFilters.status = null
  }
  pagination.page = 1
  tickets.value = []
  void loadTickets()
}, { flush: 'sync' })

onScopeDispose(() => {
  mounted = false
  requestSequence++
})
</script>

<template>
  <div class="support-ticket-page">
    <NSpace vertical :size="12">
      <div class="page-heading">
        <div>
          <h2>工单支持</h2>
        </div>
        <NButton :loading="loading" @click="loadTickets">
          刷新
        </NButton>
      </div>

      <NTabs v-if="isSupport" type="segment" :value="supportQueue" @update:value="changeSupportQueue">
        <NTab name="CLAIMABLE">待领取</NTab>
        <NTab name="MINE">我的工单</NTab>
      </NTabs>

      <NCard size="small" :bordered="false">
        <NGrid cols="1 s:2 m:3 l:4" :x-gap="12" :y-gap="4" responsive="screen">
          <NFormItemGi v-if="!isSupport" label="待办队列" feedback="仅包含待处理和处理中工单">
            <NSwitch aria-label="待办队列" :value="activeOnly" @update:value="changeActiveOnly" />
          </NFormItemGi>
          <NFormItemGi v-if="!isSupport" label="分配范围">
            <NSelect
              v-model:value="filters.assignment"
              :options="assignmentOptions"
              clearable
              placeholder="所有工单"
            />
          </NFormItemGi>
          <NFormItemGi label="状态">
            <NSelect
              v-model:value="filters.status"
              :options="statusOptions"
              clearable
              placeholder="全部状态"
            />
          </NFormItemGi>
          <NFormItemGi label="服务类型">
            <NSelect
              v-model:value="filters.serviceType"
              :options="SUPPORT_SERVICE_TYPE_OPTIONS"
              clearable
              placeholder="全部类型"
            />
          </NFormItemGi>
          <NFormItemGi label="优先级">
            <NSelect
              v-model:value="filters.priority"
              :options="SUPPORT_TICKET_PRIORITY_OPTIONS"
              clearable
              placeholder="全部优先级"
            />
          </NFormItemGi>
          <NFormItemGi label="客户用户名" feedback="精确匹配，最多 50 个字符">
            <NInput
              v-model:value="filters.customerUsername"
              maxlength="50"
              clearable
              placeholder="精确查询"
              @keyup.enter="searchTickets"
            />
          </NFormItemGi>
          <NFormItemGi label="订单号" feedback="精确匹配，最多 32 个字符">
            <NInput
              v-model:value="filters.orderNo"
              maxlength="32"
              clearable
              placeholder="精确查询"
              @keyup.enter="searchTickets"
            />
          </NFormItemGi>
        </NGrid>
        <NSpace justify="end">
          <NButton @click="resetFilters">重置筛选</NButton>
          <NButton type="primary" @click="searchTickets">
            查询
          </NButton>
        </NSpace>
      </NCard>

      <NCard size="small" :bordered="false">
        <template #header>
          <div class="table-header">
            <span>工单列表</span>
            <NText depth="3" class="result-summary">{{ resultSummary }}</NText>
          </div>
        </template>

        <NDataTable
          :columns="columns"
          :data="tickets"
          :loading="loading"
          :pagination="false"
          :scroll-x="1280"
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

    <SupportTicketDetailDrawer
      :open="detailOpen"
      :ticket-id="selectedTicketId"
      @update:open="changeDetailOpen"
      @updated="loadTickets"
    />
  </div>
</template>

<style scoped>
.support-ticket-page {
  display: flex;
  flex-direction: column;
}

.page-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
}

.page-heading h2 {
  margin: 0 0 4px;
  font-size: 22px;
}

.table-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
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

@media (max-width: 640px) {
  .page-heading,
  .table-header {
    align-items: flex-start;
    flex-direction: column;
  }
}
</style>
