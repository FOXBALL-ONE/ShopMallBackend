<script setup lang="ts">
import { Boxes, Pencil, Plus, RotateCcw, Settings2, Tags, Trash2 } from '@lucide/vue'
import { computed, h, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { DataTableColumns, TagProps } from 'naive-ui'
import { NButton, NImage, NTag, useMessage } from 'naive-ui'
import type { UserInfo } from '~/types/http'
import type { Product, ProductCategory, ProductListQuery, ProductStatus, ProductType, ProductVariant, StockAdjustment, StockMovement, Tag } from '~/types/product'
import { createRequestGeneration, DEFAULT_LOW_STOCK_THRESHOLD, integerInRange, integerNumber, MAX_LOW_STOCK_THRESHOLD } from '~/utils/product-input'

definePageMeta({ layout: 'default' })

const api = useProductApi()
const route = useRoute()
const message = useMessage()
const { confirmDeleteRequest } = useDeleteConfirmation()
const products = ref<Product[]>([])
const productTypes = ref<ProductType[]>([])
const categories = ref<ProductCategory[]>([])
const tags = ref<Tag[]>([])
const loading = ref(false)
const busyId = ref<number | null>(null)
let requestSequence = 0
const detailRequests = createRequestGeneration()
const metadataRequests = createRequestGeneration()

const filters = reactive<{
  productType: string | null
  status: ProductStatus | null
  deleted: 'CURRENT' | 'DELETED' | 'ALL'
  keyword: string
  lowStock: boolean
  lowStockThreshold: string
  sortBy: NonNullable<ProductListQuery['sort_by']>
  ascending: boolean
}>({
  productType: null,
  status: null,
  deleted: 'CURRENT',
  keyword: '',
  lowStock: route.query.low_stock === 'true',
  lowStockThreshold: typeof route.query.low_stock_threshold === 'string'
    && integerInRange(route.query.low_stock_threshold, '0', MAX_LOW_STOCK_THRESHOLD)
    ? route.query.low_stock_threshold
    : String(DEFAULT_LOW_STOCK_THRESHOLD),
  sortBy: 'UPDATED_AT',
  ascending: false,
})

const appliedFilters = reactive({ ...filters })
const appliedLowStockThreshold = ref(DEFAULT_LOW_STOCK_THRESHOLD)
const pagination = reactive({ page: 1, pageSize: 20, totalItems: 0, pageCount: 1 })
const typeOptions = computed(() => productTypes.value.map(type => ({ label: type.name, value: type.code })))
const typeNames = computed(() => new Map(productTypes.value.map(type => [type.code, type.name])))
const statusOptions = [{ label: '上架', value: 'ACTIVE' }, { label: '下架', value: 'INACTIVE' }]
const deletedOptions = [
  { label: '正常商品', value: 'CURRENT' },
  { label: '已删除商品', value: 'DELETED' },
  { label: '全部', value: 'ALL' },
]
const sortOptions = [
  { label: '更新时间', value: 'UPDATED_AT' },
  { label: '创建时间', value: 'CREATED_AT' },
  { label: '名称', value: 'NAME' },
  { label: '最低价格', value: 'PRICE' },
  { label: '总库存', value: 'STOCK' },
  { label: '总销量', value: 'SALES' },
]

async function loadMetadata() {
  const generation = metadataRequests.next()
  try {
    const [types, categoryList, tagList] = await Promise.all([
      api.listProductTypes(),
      api.listCategories(),
      api.listTags(),
    ])
    if (!metadataRequests.isCurrent(generation)) return
    productTypes.value = types
    categories.value = categoryList
    tags.value = tagList
  } catch (error) {
    if (!metadataRequests.isCurrent(generation)) return
    message.error(`加载商品元数据失败：${errorMessage(error)}`)
  }
}

async function loadProducts() {
  const sequence = ++requestSequence
  const current = { ...appliedFilters }
  loading.value = true
  try {
    const query: ProductListQuery = {
      page: pagination.page,
      size: pagination.pageSize,
      sort_by: current.sortBy,
      ascending: current.ascending,
      deleted: current.deleted === 'ALL' ? undefined : current.deleted === 'DELETED',
    }
    if (current.productType) query.product_type = current.productType
    if (current.status) query.status = current.status
    if (current.keyword.trim()) query.keyword = current.keyword.trim()
    if (current.lowStock) {
      query.low_stock = true
      query.low_stock_threshold = integerNumber(current.lowStockThreshold, '0', MAX_LOW_STOCK_THRESHOLD)
      query.status = 'ACTIVE'
      query.deleted = false
    }
    const result = await api.listProducts(query)
    if (sequence !== requestSequence) return
    products.value = result.list
    appliedLowStockThreshold.value = query.low_stock_threshold ?? DEFAULT_LOW_STOCK_THRESHOLD
    pagination.totalItems = result.pagination.totalItems
    pagination.pageCount = Math.max(result.pagination.totalPages, 1)
  } catch (error) {
    if (sequence !== requestSequence) return
    products.value = []
    pagination.totalItems = 0
    pagination.pageCount = 1
    message.error(`加载商品失败：${errorMessage(error)}`)
  } finally {
    if (sequence === requestSequence) loading.value = false
  }
}

async function search() {
  if (filters.lowStock && !integerInRange(filters.lowStockThreshold, '0', MAX_LOW_STOCK_THRESHOLD)) {
    message.warning(`低库存阈值须为 0 至 ${MAX_LOW_STOCK_THRESHOLD} 的整数`)
    return
  }
  Object.assign(appliedFilters, filters)
  pagination.page = 1
  await loadProducts()
}

async function resetFilters() {
  Object.assign(filters, {
    productType: null,
    status: null,
    deleted: 'CURRENT',
    keyword: '',
    lowStock: false,
    lowStockThreshold: String(DEFAULT_LOW_STOCK_THRESHOLD),
    sortBy: 'UPDATED_AT',
    ascending: false,
  })
  await search()
}

const drawerOpen = ref(false)
const editingProduct = ref<Product | null>(null)
const drawerSession = ref(0)
const detailLoadingId = ref<number | null>(null)

function openCreate() {
  detailRequests.next()
  detailLoadingId.value = null
  drawerSession.value += 1
  editingProduct.value = null
  drawerOpen.value = true
}

async function openEdit(row: Product) {
  const generation = detailRequests.next()
  detailLoadingId.value = row.id
  try {
    const product = await api.getProduct(row.id)
    if (!detailRequests.isCurrent(generation)) return
    drawerSession.value += 1
    editingProduct.value = product
    drawerOpen.value = true
  } catch (error) {
    if (!detailRequests.isCurrent(generation)) return
    message.error(`加载商品详情失败：${errorMessage(error)}`)
  } finally {
    if (detailRequests.isCurrent(generation)) detailLoadingId.value = null
  }
}

watch(drawerOpen, open => {
  if (!open) { detailRequests.next(); detailLoadingId.value = null }
}, { flush: 'sync' })

async function toggleStatus(row: Product) {
  busyId.value = row.id
  try {
    await api.changeStatus(row.id, row.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE')
    await loadProducts()
  } catch (error) {
    message.error(`更新商品状态失败：${errorMessage(error)}`)
  } finally {
    busyId.value = null
  }
}

function removeProduct(row: Product) {
  confirmDeleteRequest({
    title: '删除商品',
    content: `确认删除“${row.name}”？`,
    positiveText: '删除',
    onConfirm: async () => {
      busyId.value = row.id
      try {
        await api.deleteProducts([row.id])
        await loadProducts()
      } catch (error) {
        message.error(`删除商品失败：${errorMessage(error)}`)
      } finally {
        busyId.value = null
      }
    },
  })
}

async function restoreProduct(row: Product) {
  busyId.value = row.id
  try {
    await api.restoreProduct(row.id)
    await loadProducts()
  } catch (error) {
    message.error(`恢复商品失败：${errorMessage(error)}`)
  } finally {
    busyId.value = null
  }
}

function permanentlyDelete(row: Product) {
  confirmDeleteRequest({
    tone: 'error',
    title: '永久删除商品',
    content: `确认永久删除“${row.name}”？此操作无法恢复。`,
    positiveText: '永久删除',
    onConfirm: async () => {
      busyId.value = row.id
      try {
        await api.permanentlyDeleteProducts([row.id])
        await loadProducts()
      } catch (error) {
        message.error(`永久删除失败：${errorMessage(error)}`)
      } finally {
        busyId.value = null
      }
    },
  })
}

const stockOpen = ref(false)
const stockProduct = ref<Product | null>(null)
const selectedVariantId = ref<number | null>(null)
const stockAdjustment = ref('1')
const stockReason = ref('')
const stockSubmitting = ref(false)
const stockHistory = ref<StockAdjustment[]>([])
const stockMovements = ref<StockMovement[]>([])
const stockMovementsLoading = ref(false)
const stockMovementsError = ref('')
const stockHistoryLoading = ref(false)
const stockHistoryError = ref('')
const stockDetailsLoading = ref(false)
const stockDetailsError = ref('')
const stockPagination = reactive({ page: 1, size: 10, totalItems: 0 })
const stockMovementPagination = reactive({ page: 1, size: 10, totalItems: 0 })
const stockHistoryRequests = createRequestGeneration()
const stockDetailRequests = createRequestGeneration()
const stockMovementRequests = createRequestGeneration()
const archivedVariantId = ref('')
interface PendingStockRequest {
  key: string
  variantId: number
  adjustment: number
  reason: string
}
const adminUser = useCookie<UserInfo | null>('admin_user_info')
const stockOperatorId = computed(() => adminUser.value?.role === 'ADMIN' ? adminUser.value.id : null)
const pendingStockRequest = ref<PendingStockRequest>()
let stockSession = 0
const selectedVariant = computed(() => stockProduct.value?.variants.find(variant => variant.id === selectedVariantId.value) ?? null)
const variantOptions = computed(() => stockProduct.value?.variants.map(variant => ({
  label: `${variant.sku} · ${variant.size || '-'} · ${variant.color}`,
  value: variant.id,
})) ?? [])

function stockRequestStorageKey(operatorId: number, productId: number) {
  return `admin-stock-adjustment:${operatorId}:${productId}`
}

function readPendingStockRequest(storageKey: string): PendingStockRequest | undefined {
  // Keep the recovery path for a tab opened on the previous version.
  const raw = localStorage.getItem(storageKey) ?? sessionStorage.getItem(storageKey)
  try {
    const saved = JSON.parse(raw ?? 'null') as Partial<PendingStockRequest> | null
    if (saved && typeof saved.key === 'string' && /^[a-f0-9]{32}$/.test(saved.key)
      && typeof saved.variantId === 'number' && Number.isSafeInteger(saved.variantId) && saved.variantId > 0
      && typeof saved.adjustment === 'number' && Number.isInteger(saved.adjustment) && saved.adjustment !== 0
      && Math.abs(saved.adjustment) <= 1000000 && typeof saved.reason === 'string'
      && saved.reason.trim().length > 0 && saved.reason.length <= 500) {
      return { key: saved.key, variantId: saved.variantId, adjustment: saved.adjustment, reason: saved.reason }
    }
  } catch {
    // A corrupt record cannot supply a retry key.
  }
}

function retainStockRequest(storageKey: string, operation: PendingStockRequest) {
  // Persist before sending so a browser close or lost response can be recovered.
  localStorage.setItem(storageKey, JSON.stringify(operation))
  try { sessionStorage.removeItem(storageKey) } catch { /* The record is already in persistent storage. */ }
}

function resolveStockRequest(storageKey: string, operation: PendingStockRequest) {
  if (readPendingStockRequest(storageKey)?.key === operation.key) localStorage.removeItem(storageKey)
  if (pendingStockRequest.value?.key === operation.key) pendingStockRequest.value = undefined
}

function withStockRequestLock<T>(storageKey: string, action: () => T): Promise<T> {
  if (navigator.locks) return navigator.locks.request(storageKey, action)

  // Web Locks requires a secure context. A read/write transaction also serializes tabs on HTTP.
  return new Promise((resolve, reject) => {
    const request = indexedDB.open('shopmall-admin-inventory', 1)
    let blocked = false
    request.onupgradeneeded = () => { request.result.createObjectStore('lock') }
    request.onerror = () => reject(request.error)
    request.onblocked = () => {
      blocked = true
      reject(new Error('库存调整存储正在使用'))
    }
    request.onsuccess = () => {
      const db = request.result
      if (blocked) {
        db.close()
        return
      }
      const transaction = db.transaction('lock', 'readwrite')
      let result: T
      const acquire = transaction.objectStore('lock').get(storageKey)
      acquire.onsuccess = () => {
        try {
          result = action()
        } catch (error) {
          transaction.abort()
          reject(error)
        }
      }
      transaction.oncomplete = () => { db.close(); resolve(result) }
      transaction.onabort = () => { db.close(); reject(transaction.error) }
    }
  })
}

function showPendingStockRequest(operation: PendingStockRequest) {
  pendingStockRequest.value = operation
  selectedVariantId.value = operation.variantId
  stockAdjustment.value = String(operation.adjustment)
  stockReason.value = operation.reason
}

function openStock(row: Product | null) {
  if (stockSubmitting.value) return
  stockSession += 1
  stockOpen.value = false
  stockProduct.value = row
  archivedVariantId.value = ''
  const operatorId = stockOperatorId.value
  let pending: PendingStockRequest | undefined
  if (row && operatorId != null) {
    try {
      pending = readPendingStockRequest(stockRequestStorageKey(operatorId, row.id))
    } catch {
      // A storage failure does not prevent opening the stock and history views.
    }
  }
  if (pending) showPendingStockRequest(pending)
  else {
    pendingStockRequest.value = undefined
    selectedVariantId.value = row?.variants[0]?.id ?? null
    stockAdjustment.value = '1'
    stockReason.value = ''
  }
  stockOpen.value = true
}

async function loadStockDetails() {
  const generation = stockDetailRequests.next()
  const productId = stockProduct.value?.id
  stockDetailsError.value = ''
  stockDetailsLoading.value = false
  if (!stockOpen.value || productId == null) return
  stockDetailsLoading.value = true
  try {
    const latestProduct = await api.getProduct(productId)
    if (stockDetailRequests.isCurrent(generation)) stockProduct.value = latestProduct
  } catch (error) {
    if (stockDetailRequests.isCurrent(generation)) stockDetailsError.value = `加载当前库存失败：${errorMessage(error)}`
  } finally {
    if (stockDetailRequests.isCurrent(generation)) stockDetailsLoading.value = false
  }
}

async function loadAdjustmentRecords() {
  const generation = stockHistoryRequests.next()
  const variantId = selectedVariantId.value
  stockHistory.value = []
  stockHistoryError.value = ''
  stockHistoryLoading.value = false
  if (!stockOpen.value || variantId == null) return
  stockHistoryLoading.value = true
  try {
    const result = await api.listStockAdjustments(variantId, stockPagination.page, stockPagination.size)
    if (!stockHistoryRequests.isCurrent(generation)) return
    stockHistory.value = result.list
    stockPagination.totalItems = result.pagination.totalItems
  } catch (error) {
    if (stockHistoryRequests.isCurrent(generation)) {
      stockHistoryError.value = `加载人工库存调整记录失败：${errorMessage(error)}`
      stockPagination.totalItems = 0
    }
  } finally {
    if (stockHistoryRequests.isCurrent(generation)) stockHistoryLoading.value = false
  }
}

async function loadOrderStockMovements() {
  const generation = stockMovementRequests.next()
  const variantId = selectedVariantId.value
  stockMovements.value = []
  stockMovementsError.value = ''
  stockMovementsLoading.value = false
  if (!stockOpen.value || variantId == null) return
  stockMovementsLoading.value = true
  try {
    const result = await api.listStockMovements(variantId, stockMovementPagination.page, stockMovementPagination.size)
    if (!stockMovementRequests.isCurrent(generation)) return
    stockMovements.value = result.list
    stockMovementPagination.totalItems = result.pagination.totalItems
  } catch (error) {
    if (!stockMovementRequests.isCurrent(generation)) return
    stockMovementsError.value = `加载订单库存变动失败：${errorMessage(error)}`
    stockMovementPagination.totalItems = 0
  } finally {
    if (stockMovementRequests.isCurrent(generation)) stockMovementsLoading.value = false
  }
}

async function loadStockHistory() {
  await Promise.all([loadStockDetails(), loadAdjustmentRecords(), loadOrderStockMovements()])
}

function searchArchivedStockHistory() {
  if (!integerInRange(archivedVariantId.value, '1', String(Number.MAX_SAFE_INTEGER))) {
    message.warning('SKU ID 须为 1 至 9007199254740991 的整数')
    return
  }
  const variantId = Number(archivedVariantId.value)
  if (variantId === selectedVariantId.value) {
    stockPagination.page = 1
    stockMovementPagination.page = 1
    void loadStockHistory()
  } else selectedVariantId.value = variantId
}

watch([stockOpen, selectedVariantId], () => {
  stockPagination.page = 1
  stockPagination.totalItems = 0
  stockMovementPagination.page = 1
  stockMovementPagination.totalItems = 0
  void loadStockHistory()
}, { flush: 'sync' })
watch(stockOpen, open => { if (!open) stockSession += 1 }, { flush: 'sync' })
watch(stockOperatorId, () => {
  stockOpen.value = false
  pendingStockRequest.value = undefined
}, { flush: 'sync' })
onBeforeUnmount(() => {
  requestSequence += 1
  detailRequests.next()
  metadataRequests.next()
  stockHistoryRequests.next()
  stockDetailRequests.next()
  stockMovementRequests.next()
  stockSession += 1
})

async function submitStock() {
  const productId = stockProduct.value?.id
  if (stockSubmitting.value || productId == null || !stockOpen.value) return
  const operatorId = stockOperatorId.value
  if (operatorId == null) {
    message.warning('请重新登录管理员账号后调整库存')
    return
  }
  const storageKey = stockRequestStorageKey(operatorId, productId)
  const session = stockSession
  const advertised = pendingStockRequest.value
  let operation: PendingStockRequest | undefined
  stockSubmitting.value = true
  try {
    operation = await withStockRequestLock(storageKey, () => {
      if (session !== stockSession || !stockOpen.value || operatorId !== stockOperatorId.value) return
      const pending = readPendingStockRequest(storageKey)
      if (pending) {
        showPendingStockRequest(pending)
        if (pending.key === advertised?.key) {
          retainStockRequest(storageKey, pending)
          return pending
        }
        message.warning('发现待确认的库存调整，请核对后重试该操作')
        return
      }
      if (advertised) {
        pendingStockRequest.value = undefined
        stockReason.value = ''
        message.warning('原库存调整已在其他页面处理，请刷新后核对库存')
        void loadStockHistory()
        return
      }
      const variantId = selectedVariant.value?.id
      if (stockDetailsLoading.value || stockDetailsError.value || !variantId || stockProduct.value?.deletedAt) return
      if (!integerInRange(stockAdjustment.value, '-1000000', '1000000') || BigInt(stockAdjustment.value.trim()) === 0n) {
        message.warning('调整量须为 -1000000 至 1000000 的非零整数')
        return
      }
      const reason = stockReason.value.trim()
      if (!reason || reason.length > 500) {
        message.warning('请填写调账原因，长度须为 1 至 500 个字符，不能只含空白字符')
        return
      }
      const next = {
        key: Array.from(crypto.getRandomValues(new Uint8Array(16)), value => value.toString(16).padStart(2, '0')).join(''),
        variantId,
        adjustment: integerNumber(stockAdjustment.value, '-1000000', '1000000'),
        reason,
      }
      retainStockRequest(storageKey, next)
      pendingStockRequest.value = next
      return next
    })
    if (!operation || session !== stockSession || stockOperatorId.value !== operatorId) return
    const requested = operation
    await api.adjustVariantStock(requested.variantId, requested.adjustment, requested.reason, requested.key, operatorId)
    let cleared = false
    try {
      await withStockRequestLock(storageKey, () => resolveStockRequest(storageKey, requested))
      cleared = true
    } catch {
      // The server confirmed the mutation. Keep the original key available for a safe replay.
    }
    if (session === stockSession && stockOpen.value) {
      if (cleared) stockReason.value = ''
      stockPagination.page = 1
      if (cleared) message.success('库存已调整')
      else message.warning('库存已调整，待确认记录未能清除。恢复浏览器存储后可重试核对。')
      await loadStockHistory()
    }
    await loadProducts()
  } catch (error) {
    const submitted = operation
    if (!submitted) {
      if (session === stockSession) message.error('无法保存待确认的调整，请开启浏览器存储后重试')
      return
    }
    const status = (error as { statusCode?: number } | null)?.statusCode
    // This tab's authentication failure cannot settle the operation across tabs.
    const authenticationRejected = status === 401 || status === 403
    const rejected = status != null && [400, 404, 409, 422].includes(status)
    if (rejected) {
      try { await withStockRequestLock(storageKey, () => resolveStockRequest(storageKey, submitted)) } catch { /* Retain the retry key. */ }
    }
    if (session === stockSession) {
      if (rejected) message.error(`调整库存失败：${errorMessage(error)}`)
      else if (authenticationRejected) message.error('库存调整结果尚未确认，请核对管理员会话后重试本次调整')
      else message.error('库存调整结果尚未确认，请重试本次调整')
    }
  } finally {
    stockSubmitting.value = false
  }
}


function statusType(status: ProductStatus): TagProps['type'] {
  return status === 'ACTIVE' ? 'success' : 'warning'
}

function priceRange(variants: ProductVariant[]): string {
  if (!variants.length) return '-'
  const prices = variants.map(variant => Number(variant.price)).filter(Number.isFinite)
  if (!prices.length) return '-'
  const min = Math.min(...prices).toFixed(2)
  const max = Math.max(...prices).toFixed(2)
  return min === max ? `$${min}` : `$${min} - $${max}`
}

function formatTime(value?: string | null): string {
  if (!value) return '-'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

function errorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const value = error as { statusMessage?: string; message?: string }
    return value.statusMessage || value.message || '未知错误'
  }
  return String(error || '未知错误')
}

const columns: DataTableColumns<Product> = [
  {
    title: '商品',
    key: 'product',
    minWidth: 250,
    fixed: 'left',
    render: row => {
      const image = row.images.find(item => item.primary) ?? row.images[0]
      return h('div', { class: 'product-cell' }, [
        image
          ? h(NImage, { src: image.url, width: 48, height: 48, objectFit: 'cover', previewDisabled: true, class: 'product-thumb' })
          : h('div', { class: 'product-thumb product-thumb-empty' }, '无图'),
        h('div', { class: 'product-copy' }, [
          h('strong', row.name),
          h('span', `#${row.id} · ${typeNames.value.get(row.productType) ?? row.productType}`),
        ]),
      ])
    },
  },
  {
    title: 'SKU 状态',
    key: 'variants',
    width: 112,
    align: 'right',
    render: row => `${row.variants.filter(variant => variant.status === 'ACTIVE').length} / ${row.variants.length} 启用`,
  },
  { title: '价格区间', key: 'price', width: 150, align: 'right', render: row => priceRange(row.variants) },
  { title: '总库存', key: 'stock', width: 90, align: 'right', render: row => row.variants.reduce((sum, variant) => sum + variant.warehouseVolume, 0) },
  {
    title: () => `低库存 SKU (≤${appliedLowStockThreshold.value})`,
    key: 'lowStock',
    width: 155,
    align: 'right',
    render: row => row.deletedAt || row.status !== 'ACTIVE' ? 0
      : row.variants.filter(variant => variant.status === 'ACTIVE' && variant.warehouseVolume <= appliedLowStockThreshold.value).length,
  },
  {
    title: '商品状态',
    key: 'status',
    width: 100,
    render: row => row.deletedAt
      ? h(NTag, { type: 'error', size: 'small', bordered: false }, { default: () => '已删除' })
      : h(NTag, { type: statusType(row.status), size: 'small', bordered: false }, { default: () => row.status === 'ACTIVE' ? '上架' : '下架' }),
  },
  { title: '更新时间', key: 'updatedAt', width: 170, render: row => formatTime(row.updatedAt) },
  {
    title: '操作',
    key: 'actions',
    width: 250,
    fixed: 'right',
    render: row => h('div', { class: 'row-actions' }, row.deletedAt
      ? [
          h(NButton, { size: 'small', tertiary: true, onClick: () => openStock(row) }, { default: () => '库存记录' }),
          h(NButton, { size: 'small', tertiary: true, loading: busyId.value === row.id, onClick: () => restoreProduct(row) }, { default: () => '恢复' }),
          h(NButton, { size: 'small', tertiary: true, type: 'error', disabled: busyId.value !== null, onClick: () => permanentlyDelete(row) }, { default: () => '永久删除' }),
        ]
      : [
          h(NButton, { size: 'small', tertiary: true, loading: detailLoadingId.value === row.id, onClick: () => openEdit(row) }, { default: () => '编辑' }),
          h(NButton, { size: 'small', tertiary: true, onClick: () => openStock(row) }, { default: () => '库存' }),
          h(NButton, { size: 'small', tertiary: true, onClick: () => toggleStatus(row) }, { default: () => row.status === 'ACTIVE' ? '下架' : '上架' }),
          h(NButton, { size: 'small', tertiary: true, type: 'error', onClick: () => removeProduct(row) }, { default: () => '删除' }),
        ]),
  },
]

const tagManagerOpen = ref(false)
const stockColumns: DataTableColumns<StockAdjustment> = [
  { title: '流水 ID', key: 'id', width: 95 },
  { title: 'SKU ID', key: 'variantId', width: 95 },
  { title: '操作人 ID', key: 'operatorId', width: 100 },
  { title: '原因', key: 'reason', minWidth: 180 },
  { title: '调整量', key: 'adjustment', width: 90 },
  { title: '调整前', key: 'stockBefore', width: 90 },
  { title: '调整后', key: 'stockAfter', width: 90 },
  { title: '时间', key: 'createdAt', width: 170, render: row => formatTime(row.createdAt) },
]
const stockMovementKinds: Record<string, string> = {
  ORDER_RESERVATION: '下单扣减',
  ORDER_CANCELLATION: '取消订单回库',
  ORDER_TIMEOUT: '超时回库',
  PAYMENT_STOCK_RELEASE: '支付终止回库',
  REFUND_RESTOCK: '退款回库',
  DISPUTE_RESTOCK: '支付争议回库',
}
const stockMovementColumns: DataTableColumns<StockMovement> = [
  { title: '订单号', key: 'orderNo', minWidth: 160 },
  { title: '变动类型', key: 'kind', width: 150, render: row => stockMovementKinds[row.kind] ?? row.kind },
  { title: '变动量', key: 'quantityChange', width: 85, render: row => row.quantityChange > 0 ? `+${row.quantityChange}` : String(row.quantityChange) },
  { title: '时间', key: 'createdAt', width: 170, render: row => formatTime(row.createdAt) },
]

onMounted(async () => {
  await loadMetadata()
  await loadProducts()
})
</script>

<template>
  <div class="products-page">
    <header class="page-header">
      <div>
        <h2>商品管理</h2>
        <NText depth="3">{{ pagination.totalItems }} 个商品款式</NText>
      </div>
      <NSpace>
        <NButton @click="openStock(null)">
          <template #icon><Boxes :size="16" /></template>
          按 SKU 查询库存记录
        </NButton>
        <NButton @click="navigateTo('/product-metadata')">
          <template #icon><Settings2 :size="16" /></template>
          类型与分类
        </NButton>
        <NButton @click="tagManagerOpen = true">
          <template #icon><Tags :size="16" /></template>
          标签
        </NButton>
        <NButton type="primary" @click="openCreate">
          <template #icon><Plus :size="16" /></template>
          新增商品
        </NButton>
      </NSpace>
    </header>

    <section class="filter-band">
      <NSelect v-model:value="filters.productType" :options="typeOptions" clearable placeholder="全部类型" />
      <NSelect :value="filters.lowStock ? 'ACTIVE' : filters.status" :options="statusOptions" :disabled="filters.lowStock"
        clearable placeholder="全部状态" @update:value="value => { filters.status = value }" />
      <NSelect :value="filters.lowStock ? 'CURRENT' : filters.deleted" :options="deletedOptions" :disabled="filters.lowStock"
        placeholder="删除状态" @update:value="value => { filters.deleted = value }" />
      <div class="field-with-hint">
        <NInput v-model:value="filters.keyword" clearable maxlength="200" placeholder="商品名称" @keyup.enter="search" />
        <small class="field-hint">按商品名称查询，最多 200 个字符。</small>
      </div>
      <div class="low-stock-filter">
        <NCheckbox v-model:checked="filters.lowStock">低库存</NCheckbox>
        <div class="field-with-hint">
          <NInput v-model:value="filters.lowStockThreshold" :disabled="!filters.lowStock" />
          <small class="field-hint">阈值为 0 至 {{ MAX_LOW_STOCK_THRESHOLD }} 的整数。启用时仅查询未删除的上架商品与其启用 SKU。</small>
        </div>
      </div>
      <NSelect v-model:value="filters.sortBy" :options="sortOptions" />
      <NRadioGroup v-model:value="filters.ascending" size="small">
        <NRadioButton :value="false">降序</NRadioButton>
        <NRadioButton :value="true">升序</NRadioButton>
      </NRadioGroup>
      <NSpace justify="end">
        <NButton :disabled="loading" @click="resetFilters">重置</NButton>
        <NButton type="primary" :loading="loading" @click="search">查询</NButton>
      </NSpace>
    </section>

    <section class="table-band">
      <NDataTable
        :columns="columns"
        :data="products"
        :loading="loading"
        :pagination="false"
        :row-key="row => row.id"
        :scroll-x="1250"
        size="small"
      />
      <div class="pagination-bar">
        <NPagination
          v-model:page="pagination.page"
          v-model:page-size="pagination.pageSize"
          :item-count="pagination.totalItems"
          :page-sizes="[10, 20, 50, 100]"
          show-size-picker
          @update:page="loadProducts"
          @update:page-size="() => { pagination.page = 1; loadProducts() }"
        />
      </div>
    </section>

    <ProductFormDrawer
      :key="drawerSession"
      v-model:open="drawerOpen"
      :product="editingProduct"
      :product-types="productTypes"
      :categories="categories"
      :tags="tags"
      @submitted="loadProducts"
    />

    <TagManagerDrawer v-model:open="tagManagerOpen" @changed="value => { tags = value }" />

    <NModal
      v-model:show="stockOpen"
      preset="card"
      :title="stockProduct ? 'SKU 与库存' : '按 SKU 查询库存记录'"
      :style="{ width: 'min(760px, calc(100vw - 32px))' }"
      :mask-closable="!stockSubmitting"
      :closable="!stockSubmitting"
      :close-on-esc="!stockSubmitting"
    >
      <div v-if="stockProduct" class="sku-list" role="list" aria-label="SKU 列表">
        <button
          v-for="variant in stockProduct?.variants ?? []"
          :key="variant.id"
          type="button"
          class="sku-row"
          :class="{ selected: selectedVariantId === variant.id }"
          :disabled="stockSubmitting || !!pendingStockRequest"
          @click="selectedVariantId = variant.id"
        >
          <span><strong>{{ variant.sku }}</strong><small>#{{ variant.id }} · {{ variant.size || '无尺码' }} · {{ variant.color }}</small></span>
          <span>USD {{ variant.price }}</span>
          <span>库存 {{ stockDetailsLoading ? '查询中' : stockDetailsError ? '待刷新' : variant.warehouseVolume }}</span>
          <NTag :type="variant.status === 'ACTIVE' ? 'success' : 'default'" size="small" :bordered="false">
            {{ variant.status === 'ACTIVE' ? '启用' : '停用' }}
          </NTag>
        </button>
      </div>
      <NAlert v-if="stockDetailsError" type="error">{{ stockDetailsError }}，请点击“查询 / 刷新”重试。</NAlert>
      <NForm v-if="stockProduct" label-placement="top">
        <NFormItem label="SKU">
          <div class="field-with-hint">
            <NSelect v-model:value="selectedVariantId" :options="variantOptions" :disabled="stockSubmitting || !!pendingStockRequest" filterable />
            <small class="field-hint">选择一个 SKU，查看当前库存和库存记录。</small>
          </div>
        </NFormItem>
        <NDescriptions v-if="selectedVariant" :column="2" bordered size="small" class="stock-summary">
          <NDescriptionsItem label="SKU 状态">{{ selectedVariant.status }}</NDescriptionsItem>
          <NDescriptionsItem label="当前库存">
            {{ stockDetailsLoading ? '查询中' : stockDetailsError ? '待刷新' : selectedVariant.warehouseVolume }}
          </NDescriptionsItem>
        </NDescriptions>
        <NAlert v-else-if="selectedVariantId && !stockDetailsLoading && !stockDetailsError" type="warning">该 SKU 已移除，可在下方查看保留的库存记录。</NAlert>
        <NFormItem v-if="!stockProduct.deletedAt || pendingStockRequest" label="调整量" required>
          <div class="field-with-hint">
            <NInput v-model:value="stockAdjustment" :disabled="stockSubmitting || !!pendingStockRequest" />
            <small class="field-hint">-1000000 至 1000000 的非零整数。出库后库存不能为负，入库后库存与仍可回库的订单数量合计最多 2147483647。</small>
          </div>
        </NFormItem>
        <NFormItem v-if="!stockProduct.deletedAt || pendingStockRequest" label="调账原因" required>
          <div class="field-with-hint">
            <NInput v-model:value="stockReason" type="textarea" :disabled="stockSubmitting || !!pendingStockRequest" />
            <small class="field-hint">必填，去除首尾空白后须为 1 至 500 个字符。</small>
          </div>
        </NFormItem>
      </NForm>
      <NForm v-else label-placement="top" @submit.prevent="searchArchivedStockHistory">
        <NFormItem label="SKU ID">
          <div class="field-with-hint">
            <NInput v-model:value="archivedVariantId" />
            <small class="field-hint">输入 1 至 9007199254740991 的整数。已删除的 SKU 也可查询保留的库存记录。</small>
          </div>
        </NFormItem>
        <NButton :loading="stockHistoryLoading || stockMovementsLoading" attr-type="submit">查询记录</NButton>
      </NForm>
      <div class="history-toolbar">
        <strong>库存记录</strong>
        <NButton v-if="stockProduct" size="small" :loading="stockHistoryLoading || stockDetailsLoading || stockMovementsLoading"
          :disabled="!selectedVariantId" @click="loadStockHistory">查询 / 刷新</NButton>
      </div>
      <NAlert v-if="pendingStockRequest && !stockSubmitting" type="warning">上次调整的结果尚未确认。请先重试本次调整。</NAlert>
      <NTabs v-if="selectedVariantId" type="line">
        <NTabPane name="manual" tab="人工调整">
          <NAlert v-if="stockHistoryError" type="error">{{ stockHistoryError }}，请重新查询。</NAlert>
          <NDataTable :columns="stockColumns" :data="stockHistory" :loading="stockHistoryLoading" :row-key="row => row.id" :scroll-x="910" size="small" />
          <div class="pagination-bar">
            <NPagination v-model:page="stockPagination.page" v-model:page-size="stockPagination.size" :item-count="stockPagination.totalItems" :page-sizes="[10, 20, 50]"
              show-size-picker @update:page="loadAdjustmentRecords" @update:page-size="() => { stockPagination.page = 1; loadAdjustmentRecords() }" />
          </div>
        </NTabPane>
        <NTabPane name="orders" tab="订单库存变动">
          <p class="field-hint">这里只显示启用订单库存记录以来的变动。</p>
          <NAlert v-if="stockMovementsError" type="error">{{ stockMovementsError }}，请重新查询。</NAlert>
          <NDataTable :columns="stockMovementColumns" :data="stockMovements" :loading="stockMovementsLoading" :row-key="row => row.id" :scroll-x="565" size="small" />
          <div class="pagination-bar">
            <NPagination v-model:page="stockMovementPagination.page" v-model:page-size="stockMovementPagination.size" :item-count="stockMovementPagination.totalItems"
              :page-sizes="[10, 20, 50]" show-size-picker @update:page="loadOrderStockMovements"
              @update:page-size="() => { stockMovementPagination.page = 1; loadOrderStockMovements() }" />
          </div>
        </NTabPane>
      </NTabs>
      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="stockSubmitting" @click="stockOpen = false">关闭</NButton>
          <NButton
            v-if="stockProduct && (!stockProduct.deletedAt || pendingStockRequest)"
            type="primary"
            :loading="stockSubmitting"
            :disabled="!pendingStockRequest && (!selectedVariant || stockDetailsLoading || !!stockDetailsError || !stockOperatorId)"
            @click="submitStock"
          >{{ pendingStockRequest ? '重试本次调整' : '保存' }}</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.products-page {
  min-width: 0;
}

.field-with-hint { width: 100%; min-width: 0; }
.field-hint { display: block; margin-top: 5px; color: #8c8c8c; font-size: 12px; line-height: 1.4; }
.history-toolbar { display: flex; justify-content: space-between; align-items: center; margin: 16px 0 8px; }

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.page-header h2 {
  margin: 0 0 4px;
  font-size: 22px;
}

.filter-band {
  display: grid;
  grid-template-columns: repeat(4, minmax(150px, 1fr));
  gap: 12px;
  padding: 14px 0 18px;
  border-top: 1px solid #eceef1;
  border-bottom: 1px solid #eceef1;
}

.low-stock-filter {
  display: grid;
  grid-template-columns: auto minmax(90px, 1fr);
  align-items: center;
  gap: 8px;
}

.sku-list {
  max-height: 300px;
  margin-bottom: 16px;
  overflow-y: auto;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
}

.sku-row {
  width: 100%;
  min-height: 56px;
  display: grid;
  grid-template-columns: minmax(180px, 1.6fr) minmax(100px, .7fr) minmax(80px, .5fr) 64px;
  align-items: center;
  gap: 12px;
  padding: 8px 12px;
  border: 0;
  border-bottom: 1px solid #eceef1;
  color: inherit;
  background: #fff;
  text-align: left;
  cursor: pointer;
}

.sku-row:last-child {
  border-bottom: 0;
}

.sku-row.selected {
  background: #f4f7fb;
  box-shadow: inset 3px 0 #2563eb;
}

.sku-row > span:first-child {
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.sku-row strong,
.sku-row small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sku-row small {
  color: #73737d;
}

@media (max-width: 620px) {
  .sku-row {
    grid-template-columns: minmax(0, 1fr) auto;
  }

  .sku-row > span:nth-child(2),
  .sku-row > span:nth-child(3) {
    font-size: 12px;
  }
}

.table-band {
  padding-top: 18px;
}

.pagination-bar {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}

.stock-summary {
  margin-bottom: 16px;
}

:deep(.product-cell),
:deep(.row-actions) {
  display: flex;
  align-items: center;
  gap: 8px;
}

:deep(.product-thumb) {
  width: 48px;
  height: 48px;
  flex: 0 0 48px;
  overflow: hidden;
  border-radius: 4px;
}

:deep(.product-thumb-empty) {
  display: grid;
  place-items: center;
  color: #8b8b94;
  background: #f1f2f4;
  font-size: 11px;
}

:deep(.product-copy) {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

:deep(.product-copy strong) {
  max-width: 190px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

:deep(.product-copy span) {
  color: #8b8b94;
  font-size: 12px;
}

@media (max-width: 900px) {
  .page-header {
    align-items: flex-start;
    flex-direction: column;
  }

  .filter-band {
    grid-template-columns: repeat(2, minmax(140px, 1fr));
  }
}

@media (max-width: 560px) {
  .filter-band {
    grid-template-columns: 1fr;
  }
}
</style>
