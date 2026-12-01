<script setup lang="ts">
import { ArrowDown, ArrowUp, Film, ImagePlus, Trash2 } from '@lucide/vue'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import type { FormInst, FormRules, UploadCustomRequestOptions } from 'naive-ui'
import { useDialog, useMessage } from 'naive-ui'
import type {
  AttributeDefinition,
  Product,
  ProductCategory,
  ProductMutation,
  ProductType,
  Tag,
} from '~/types/product'
import { attributeHint, fixedPrice, integerInRange, INT_MAX, MAX_VARIANTS, mergeAttributes, validMaterialPercentages, validPrice, validateAttribute } from '~/utils/product-input'

const props = defineProps<{
  open: boolean
  product: Product | null
  productTypes: ProductType[]
  categories: ProductCategory[]
  tags: Tag[]
}>()

const emit = defineEmits<{
  (event: 'update:open', value: boolean): void
  (event: 'submitted'): void
}>()

const api = useProductApi()
const message = useMessage()
const dialog = useDialog()
const formRef = ref<FormInst | null>(null)
const submitting = ref(false)
const definitionsLoading = ref(false)
const definitionsError = ref('')
const loadedTypeId = ref<number | null>(null)
const pendingUploads = ref(0)
const versionConflict = ref(false)
const protectConflictDraft = ref(false)
const reloadingConflict = ref(false)
const conflictingFields = ref<string[]>([])
const conflictDraft = ref('')
const definitions = ref<AttributeDefinition[]>([])
const attributeValues = reactive<Record<string, string>>({})
const MAX_VIDEO_SIZE_BYTES = 100 * 1024 * 1024
const SUPPORTED_VIDEO_TYPES = new Set(['video/mp4', 'video/webm', 'video/ogg'])
let definitionSequence = 0
let requestedTypeId: number | null = null
const formSession = ref(0)
const formTarget = ref<{ id: number; version: number } | null>(null)
let originalProduct: Product | null = null
let initializing = false

function emptyModel(): ProductMutation {
  return {
    version: undefined,
    productTypeId: 0,
    categoryId: null,
    name: '',
    status: 'INACTIVE',
    highlights: [],
    materials: [],
    images: [],
    videoUrl: null,
    attributes: [],
    fitSense: null,
    description: null,
    designAndExtras: [],
    careInstructions: [],
    tagIds: [],
    variants: [],
  }
}

function editableProduct(product: Product): ProductMutation {
  return {
    version: product.version,
    productTypeId: product.productTypeId,
    categoryId: product.categoryId ?? null,
    name: product.name,
    status: product.status,
    highlights: [...product.highlights],
    materials: product.materials.map(item => ({ ...item })),
    images: product.images.map(item => ({ ...item })),
    videoUrl: product.videoUrl ?? null,
    attributes: product.attributes.map(item => ({ ...item })),
    fitSense: product.fitSense ?? null,
    description: product.description ?? null,
    designAndExtras: [...product.designAndExtras],
    careInstructions: [...product.careInstructions],
    tagIds: [...product.tagIds],
    variants: product.variants.map(variant => ({
      id: variant.id,
      sku: variant.sku,
      size: variant.size ?? null,
      color: variant.color,
      price: variant.price,
      warehouseVolume: String(variant.warehouseVolume),
      status: variant.status,
      displayOrder: String(variant.displayOrder),
      attributes: variant.attributes.map(attribute => ({ ...attribute })),
    })),
  }
}

const editableFieldLabels = {
  categoryId: '商品分类',
  name: '商品名称',
  status: '商品状态',
  highlights: '商品卖点',
  materials: '面料',
  images: '商品图片',
  videoUrl: '商品展示视频',
  attributes: '商品属性',
  fitSense: '版型与穿着感受',
  description: '商品描述',
  designAndExtras: '设计细节',
  careInstructions: '洗护说明',
  tagIds: '商品标签',
  variants: 'SKU',
} satisfies Record<Exclude<keyof ProductMutation, 'version' | 'productTypeId'>, string>

const model = reactive<ProductMutation>(emptyModel())
const isEditing = computed(() => formTarget.value !== null)
const definitionsReady = computed(() => loadedTypeId.value === model.productTypeId && model.productTypeId > 0 && !definitionsLoading.value && !definitionsError.value)
const historicalAttributes = computed(() => model.attributes.filter(attribute => !productDefinitions.value.some(definition => definition.code === attribute.code)))
const productDefinitions = computed(() => definitions.value.filter(definition => definition.active && definition.scope === 'PRODUCT'))
const variantDefinitions = computed(() => definitions.value.filter(definition => definition.active && definition.scope === 'VARIANT'))
const typeOptions = computed(() => props.productTypes
  .filter(type => type.active || type.id === model.productTypeId)
  .map(type => ({ label: `${type.name} (${type.code})`, value: type.id })))
const categoryOptions = computed(() => props.categories
  .filter(category => category.status === 'ACTIVE' || category.id === model.categoryId)
  .map(category => ({ label: category.name, value: category.id })))
const tagOptions = computed(() => props.tags.map(tag => ({
  label: tag.active ? tag.name : `${tag.name}（已停用）`,
  value: tag.id,
  disabled: !tag.active && !model.tagIds.includes(tag.id),
})))

const rules: FormRules = {
  productTypeId: [{ required: true, type: 'number', min: 1, message: '请选择一个启用的商品类型', trigger: ['change'] }],
  name: [
    { required: true, message: '请输入商品名称', trigger: ['blur', 'input'] },
    { max: 200, message: '商品名称不能超过 200 个字符', trigger: ['blur', 'input'] },
  ],
}

function clearAttributeValues() {
  Object.keys(attributeValues).forEach(key => delete attributeValues[key])
}

async function loadDefinitions(typeId: number) {
  const sequence = ++definitionSequence
  const sameTypeReload = requestedTypeId === typeId
  requestedTypeId = typeId || null
  definitionsError.value = ''
  if (!sameTypeReload) definitions.value = []
  definitionsLoading.value = false
  if (!typeId) {
    loadedTypeId.value = null
    return
  }
  definitionsLoading.value = true
  try {
    const result = await api.getProductTypeDefinitions(typeId)
    if (sequence === definitionSequence && props.open) {
      definitions.value = result
      loadedTypeId.value = typeId
    }
  } catch (error) {
    if (sequence === definitionSequence) {
      if (!sameTypeReload) definitions.value = []
      definitionsError.value = `加载属性定义失败：${errorMessage(error)}`
    }
  } finally {
    if (sequence === definitionSequence) definitionsLoading.value = false
  }
}

watch(
  () => props.open,
  open => {
    formSession.value += 1
    definitionSequence += 1
    pendingUploads.value = 0
    submitting.value = false
    versionConflict.value = false
    protectConflictDraft.value = false
    reloadingConflict.value = false
    conflictingFields.value = []
    conflictDraft.value = ''
    requestedTypeId = null
    loadedTypeId.value = null
    definitionsLoading.value = false
    if (!open) return
    initializing = true
    Object.assign(model, emptyModel())
    clearAttributeValues()
    const product = props.product
    originalProduct = product ? JSON.parse(JSON.stringify(product)) : null
    formTarget.value = product ? { id: product.id, version: product.version } : null
    if (product) {
      Object.assign(model, editableProduct(product))
      product.attributes.forEach(attribute => { attributeValues[attribute.code] = attribute.value })
    } else if (props.productTypes.length) {
      model.productTypeId = props.productTypes.find(type => type.active)?.id ?? 0
    }
    initializing = false
    void loadDefinitions(model.productTypeId)
    formRef.value?.restoreValidation()
  },
  { immediate: true, flush: 'sync' },
)

watch(
  () => model.productTypeId,
  async (typeId, previousTypeId) => {
    if (initializing || !props.open || typeId === previousTypeId) return
    if (!isEditing.value) {
      clearAttributeValues()
      model.attributes = []
      model.variants.forEach(variant => { variant.attributes = [] })
    }
    await loadDefinitions(typeId)
  },
  { flush: 'sync' },
)

onBeforeUnmount(() => { formSession.value += 1; definitionSequence += 1 })

function attributeValue(code: string): string {
  return attributeValues[code] ?? ''
}

function setAttributeValue(code: string, value: unknown) {
  const normalized = value === null || value === undefined ? '' : String(value)
  if (normalized) attributeValues[code] = normalized
  else delete attributeValues[code]
}

function addMaterial() {
  if (model.materials.length >= 10) return
  model.materials.push({ name: '', percentage: '0.00' })
}

function addImageUrl() {
  if (model.images.length >= 12) return
  model.images.push({ url: '', altText: null, primary: model.images.length === 0 })
}

function removeImage(index: number) {
  const wasPrimary = model.images[index]?.primary === true
  model.images.splice(index, 1)
  if (wasPrimary && model.images[0]) model.images[0].primary = true
}

function setPrimaryImage(index: number) {
  model.images.forEach((image, imageIndex) => { image.primary = imageIndex === index })
}

function moveImage(index: number, offset: number) {
  const target = index + offset
  if (target < 0 || target >= model.images.length) return
  const [image] = model.images.splice(index, 1)
  if (image) model.images.splice(target, 0, image)
}

async function uploadImage(options: UploadCustomRequestOptions) {
  const session = formSession.value
  const file = options.file.file
  if (!file) {
    options.onError()
    return
  }
  if (!['image/jpeg', 'image/png', 'image/webp', 'image/gif'].includes(file.type.toLowerCase()) || model.images.length >= 12) {
    message.error('图片仅支持 JPEG、PNG、WebP、GIF，最多 12 张')
    options.onError()
    return
  }
  pendingUploads.value += 1
  try {
    const [uploaded] = await api.uploadImages([file])
    if (session !== formSession.value || !props.open) return
    if (!uploaded) throw new Error('上传响应缺少图片地址')
    if (model.images.length >= 12) throw new Error('图片最多 12 张')
    model.images.push({ url: uploaded.stableUrl, altText: file.name, primary: model.images.length === 0 })
    options.onFinish()
  } catch (error) {
    if (session !== formSession.value || !props.open) return
    message.error(`图片上传失败：${errorMessage(error)}`)
    options.onError()
  } finally {
    if (session === formSession.value) pendingUploads.value -= 1
  }
}

async function uploadVideo(options: UploadCustomRequestOptions) {
  const session = formSession.value
  const file = options.file.file
  if (!file) {
    options.onError()
    return
  }
  if (!SUPPORTED_VIDEO_TYPES.has(file.type.toLowerCase())) {
    message.error('商品展示视频仅支持 MP4、WebM 和 Ogg 格式（MIME：video/mp4、video/webm、video/ogg）')
    options.onError()
    return
  }
  if (file.size > MAX_VIDEO_SIZE_BYTES) {
    message.error('商品展示视频文件不能超过 100 MB（104857600 字节）')
    options.onError()
    return
  }
  pendingUploads.value += 1
  try {
    const [uploaded] = await api.uploadVideos([file])
    if (session !== formSession.value || !props.open) return
    if (!uploaded) throw new Error('上传响应缺少视频地址')
    model.videoUrl = uploaded.stableUrl
    options.onFinish()
  } catch (error) {
    if (session !== formSession.value || !props.open) return
    message.error(`视频上传失败：${errorMessage(error)}`)
    options.onError()
  } finally {
    if (session === formSession.value) pendingUploads.value -= 1
  }
}

function errorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const value = error as { statusMessage?: string; message?: string }
    return value.statusMessage || value.message || '未知错误'
  }
  return String(error || '未知错误')
}

function isUnchangedExistingVariantSpec(variant: ProductMutation['variants'][number]): boolean {
  if (variant.id == null || !originalProduct) return false
  const original = originalProduct.variants.find(item => item.id === variant.id)
  if (!original) return false
  const attributes = (values: typeof variant.attributes) => JSON.stringify(
    values
      .map(attribute => [attribute.code.trim().toLowerCase(), attribute.value.trim()] as [string, string])
      .sort((left, right) => left[0].localeCompare(right[0]) || left[1].localeCompare(right[1])),
  )
  const normalizeSize = (value: string | null | undefined) => value?.trim().toUpperCase() || null
  return normalizeSize(original.size) === normalizeSize(variant.size)
    && original.color.trim() === variant.color.trim()
    && attributes(original.attributes) === attributes(variant.attributes)
}

function validateDynamicFields(): string | null {
  if (!definitionsReady.value) return '请等待属性定义加载成功；加载失败时请点击重试'
  if (!model.name.trim() || model.name.trim().length > 200) return '商品名称必填，最多 200 个字符'
  for (const definition of productDefinitions.value) {
    const error = validateAttribute(definition, attributeValue(definition.code))
    if (error) return error
  }
  if (model.variants.length === 0 || model.variants.length > MAX_VARIANTS) return '商品须有 1 至 200 个 SKU'
  const skus = new Set<string>()
  for (const variant of model.variants) {
    const sku = variant.sku.trim().toUpperCase()
    if (!sku || !/^[A-Z0-9][A-Z0-9._-]{0,63}$/.test(sku)) return 'SKU 必须为 1 到 64 个字符，只能包含字母、数字、点、下划线和连字符，且首字符必须为字母或数字'
    if (skus.has(sku)) return `SKU 重复：${sku}`
    skus.add(sku)
    if (!variant.color.trim() || variant.color.trim().length > 50) return `SKU ${sku} 的颜色必填，最多 50 个字符`
    if ((variant.size?.trim().length ?? 0) > 30) return `SKU ${sku} 的尺码最多 30 个字符`
    if (!validPrice(variant.price)) return `SKU ${sku} 的 USD 价格必须大于 0，整数部分最多 8 位，小数部分最多 2 位`
    if (variant.id == null && !integerInRange(variant.warehouseVolume, '0', INT_MAX)) return `SKU ${sku} 的初始库存须为 0 至 ${INT_MAX} 的整数`
    if (!integerInRange(variant.displayOrder, '0', INT_MAX)) return `SKU ${sku} 的排序须为 0 至 ${INT_MAX} 的整数`
    const preserveExistingSpec = isUnchangedExistingVariantSpec(variant)
    for (const definition of variantDefinitions.value) {
      const value = variant.attributes.find(attribute => attribute.code === definition.code)?.value ?? ''
      const error = preserveExistingSpec && definition.required && !value.trim()
        ? null
        : validateAttribute(definition, value)
      if (error) return `SKU ${sku}：${error}`
    }
  }
  if (model.status === 'ACTIVE' && model.variants.every(variant => variant.status !== 'ACTIVE')) return '上架商品至少需要一个启用 SKU'
  if (model.images.length > 0 && model.images.filter(image => image.primary).length !== 1) return '有图片时必须指定一张主图'
  if (model.images.length > 12 || model.images.some(image => !image.url.trim() || image.url.trim().length > 512)) return '最多 12 张图片；图片地址必填，最多 512 个字符'
  if (model.images.some(image => (image.altText?.trim().length ?? 0) > 255)) return '图片替代文本最多 255 个字符'
  const videoUrl = model.videoUrl?.trim() || ''
  if (videoUrl.length > 512) return '商品展示视频地址不能超过 512 个字符'
  if (videoUrl && !/^https?:\/\/\S+$/i.test(videoUrl)) return '商品展示视频地址必须是 http 或 https URL'
  if (model.materials.length > 0) {
    if (model.materials.length > 10 || model.materials.some(item => !item.name.trim() || item.name.trim().length > 100)) return '面料最多 10 项；名称必填，最多 100 个字符'
    if (!validMaterialPercentages(model.materials.map(item => item.percentage))) return '面料占比须为大于 0 且不超过 100 的十进制数，小数最多 2 位，不接受科学计数法，合计必须精确为 100%'
  }
  if ((model.description?.trim().length ?? 0) > 4000) return '商品描述最多 4000 个字符'
  if ((model.fitSense?.trim().length ?? 0) > 255) return '版型与穿着感受最多 255 个字符'
  if (model.tagIds.length > 20) return '商品最多选择 20 个标签'
  for (const [label, values, limit] of [
    ['商品卖点', model.highlights, 10],
    ['设计细节', model.designAndExtras, 12],
    ['洗护说明', model.careInstructions, 12],
  ] as const) {
    if (values.length > limit || values.some(value => !value.trim() || value.trim().length > 255)) return `${label}最多 ${limit} 项，每项必填且最多 255 个字符`
  }
  return null
}

function editedProductAttributes() {
  return mergeAttributes(productDefinitions.value, originalProduct?.attributes ?? [],
    productDefinitions.value.map(definition => ({ code: definition.code, value: attributeValue(definition.code) })))
}

function requestClose() {
  if (submitting.value) return
  if (!protectConflictDraft.value) {
    emit('update:open', false)
    return
  }
  const session = formSession.value
  dialog.warning({
    title: '放弃商品修改？',
    content: '关闭后将丢弃当前草稿。你可以继续编辑，或先复制需要保留的内容。',
    positiveText: '放弃并关闭',
    negativeText: '继续编辑',
    onPositiveClick: () => {
      if (session === formSession.value && props.open) emit('update:open', false)
    },
  })
}

async function reloadConflictingProduct() {
  const session = formSession.value
  const target = formTarget.value
  const original = originalProduct
  if (!target || !original || !versionConflict.value || reloadingConflict.value || pendingUploads.value) return
  reloadingConflict.value = true
  try {
    const latestProduct = await api.getProduct(target.id)
    if (session !== formSession.value || !props.open || pendingUploads.value) return
    if (latestProduct.deletedAt) {
      message.warning('商品已删除，当前草稿仍可在此查看')
      return
    }
    if (latestProduct.productTypeId !== original.productTypeId) {
      message.warning('商品类型已变化，当前草稿仍可在此查看，请按最新类型重新编辑')
      return
    }
    const originalValues = editableProduct(original)
    const latest = editableProduct(latestProduct)
    const draft = { ...model, attributes: editedProductAttributes() }
    const latestStock = new Map(latest.variants.map(variant => [variant.id, variant.warehouseVolume]))
    const overlapping: Record<string, unknown> = {}
    function comparable(key: keyof typeof editableFieldLabels, values: ProductMutation) {
      if (key === 'variants') {
        return JSON.stringify(values.variants.map(variant => ({
          ...variant,
          warehouseVolume: variant.id == null ? variant.warehouseVolume : undefined,
        })))
      }
      if (key === 'attributes') {
        return JSON.stringify([...values.attributes].sort((a, b) => a.code.localeCompare(b.code)))
      }
      return JSON.stringify(values[key])
    }
    for (const key of Object.keys(editableFieldLabels) as Array<keyof typeof editableFieldLabels>) {
      const initialValue = comparable(key, originalValues)
      const localValue = comparable(key, draft)
      const remoteValue = comparable(key, latest)
      if (localValue === initialValue || localValue === remoteValue) continue
      if (remoteValue !== initialValue) {
        overlapping[editableFieldLabels[key]] = draft[key]
        continue
      }
      Object.assign(latest, { [key]: draft[key] })
    }
    latest.variants = latest.variants.map(variant => ({
      ...variant, warehouseVolume: latestStock.get(variant.id) ?? variant.warehouseVolume,
    }))
    formTarget.value = { id: latestProduct.id, version: latestProduct.version }
    originalProduct = latestProduct
    Object.assign(model, latest)
    clearAttributeValues()
    latest.attributes.forEach(attribute => { attributeValues[attribute.code] = attribute.value })
    conflictingFields.value = Object.keys(overlapping)
    // Retain unresolved previous drafts in the same drawer even if another version conflicts.
    if (conflictingFields.value.length) {
      const comparison = JSON.stringify(overlapping, null, 2)
      conflictDraft.value = conflictDraft.value ? `${conflictDraft.value}\n\n${comparison}` : comparison
    }
    versionConflict.value = false
    formRef.value?.restoreValidation()
  } catch (error) {
    if (session === formSession.value) message.error(`获取最新商品失败：${errorMessage(error)}`)
  } finally {
    if (session === formSession.value) reloadingConflict.value = false
  }
}

async function submit() {
  if (submitting.value || versionConflict.value || reloadingConflict.value || pendingUploads.value > 0 || !definitionsReady.value || !props.open) return
  const session = formSession.value
  const target = formTarget.value
  submitting.value = true
  try {
    try {
      await formRef.value?.validate()
    } catch {
      return
    }
    if (session !== formSession.value || !props.open || pendingUploads.value > 0) return
  const dynamicError = validateDynamicFields()
  if (dynamicError) {
    message.warning(dynamicError)
    return
  }

  const payload: ProductMutation = {
    ...model,
    name: model.name.trim(),
    highlights: model.highlights.map(value => value.trim()).filter(Boolean),
    materials: model.materials.map(item => ({ name: item.name.trim(), percentage: item.percentage.trim() })),
    images: model.images.map(image => ({ url: image.url.trim(), altText: image.altText?.trim() || null, primary: image.primary })),
    videoUrl: model.videoUrl?.trim() || null,
    attributes: editedProductAttributes(),
    fitSense: model.fitSense?.trim() || null,
    description: model.description?.trim() || null,
    designAndExtras: model.designAndExtras.map(value => value.trim()).filter(Boolean),
    careInstructions: model.careInstructions.map(value => value.trim()).filter(Boolean),
    variants: model.variants.map(variant => ({
      ...variant,
      sku: variant.sku.trim().toUpperCase(),
      size: variant.size?.trim() || null,
      color: variant.color.trim(),
      price: fixedPrice(variant.price),
      attributes: mergeAttributes(variantDefinitions.value,
        originalProduct?.variants.find(item => item.id === variant.id)?.attributes ?? [], variant.attributes),
    })),
  }

    if (!target) {
      await api.createProduct(payload)
    } else {
      await api.updateProduct(target.id, { ...payload, version: target.version })
    }
    emit('submitted')
    if (session !== formSession.value || !props.open) return
    message.success(target ? '商品已更新' : '商品已创建')
    emit('update:open', false)
  } catch (error) {
    if (target && session === formSession.value && (error as { statusCode?: number })?.statusCode === 409) {
      versionConflict.value = true
      protectConflictDraft.value = true
      message.warning('商品版本已更新，请在当前表单获取最新详情')
    } else if (session === formSession.value) message.error(`保存商品失败：${errorMessage(error)}`)
  } finally {
    if (session === formSession.value) submitting.value = false
  }
}
</script>

<template>
  <NDrawer
    :show="open"
    width="min(1080px, 100vw)"
    placement="right"
    :mask-closable="!protectConflictDraft"
    :close-on-esc="!protectConflictDraft"
    @update:show="value => { if (!value) requestClose() }"
  >
    <NDrawerContent :title="isEditing ? '编辑商品' : '新增商品'" closable :native-scrollbar="false">
      <NAlert v-if="definitionsError" type="error" class="definition-alert">
        {{ definitionsError }}。加载成功后才能保存。
        <NButton size="small" @click="loadDefinitions(model.productTypeId)">重试加载</NButton>
      </NAlert>
      <NAlert v-if="versionConflict" type="warning" class="definition-alert">
        商品版本已更新。获取最新详情后会保留未冲突的修改。
        <NButton size="small" :loading="reloadingConflict" :disabled="pendingUploads > 0" @click="reloadConflictingProduct">获取最新详情</NButton>
      </NAlert>
      <NAlert v-if="conflictDraft" type="warning" class="definition-alert">
        {{ conflictingFields.length ? `同时修改的字段（${conflictingFields.join('、')}）已填入最新值。` : '此前的冲突草稿可供核对。' }}
        <details>
          <summary>查看草稿</summary>
          <p>核对后可将草稿值复制回对应字段。</p>
          <NInput type="textarea" readonly :value="conflictDraft" aria-label="冲突前的商品草稿" />
        </details>
      </NAlert>
      <NSpin :show="definitionsLoading">
        <NForm ref="formRef" :model="model" :rules="rules" label-placement="top">
          <section class="form-section">
            <h3>基础信息</h3>
            <NGrid cols="1 m:2" :x-gap="16" responsive="screen">
              <NFormItemGi label="商品类型" path="productTypeId">
                <div class="field-with-hint">
                  <NSelect v-model:value="model.productTypeId" :options="typeOptions" :disabled="isEditing" filterable />
                  <small class="field-hint">必选；新增时选择启用类型，创建后不可更换。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="主分类">
                <div class="field-with-hint">
                  <NSelect v-model:value="model.categoryId" :options="categoryOptions" clearable filterable />
                  <small class="field-hint">可选；可保留原分类或选择启用分类。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="商品名称" path="name">
                <div class="field-with-hint">
                  <NInput v-model:value="model.name" maxlength="200" show-count />
                  <small class="field-hint">必填，去除首尾空白后最多 200 个字符。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="商品状态">
                <div class="field-with-hint">
                  <NSelect v-model:value="model.status" :options="[{ label: '上架', value: 'ACTIVE' }, { label: '下架', value: 'INACTIVE' }]" />
                  <small class="field-hint">上架商品至少需要一个启用 SKU。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="标签" :span="2">
                <div class="field-with-hint">
                  <NSelect v-model:value="model.tagIds" :options="tagOptions" :max-tag-count="5" multiple clearable filterable />
                  <small class="field-hint">最多 20 个标签；已停用标签仅可保留原选择。</small>
                </div>
              </NFormItemGi>
            </NGrid>
          </section>

          <section v-if="productDefinitions.length" class="form-section">
            <h3>类型属性</h3>
            <NGrid cols="1 m:2" :x-gap="16" responsive="screen">
              <NFormItemGi
                v-for="definition in productDefinitions"
                :key="definition.id"
                :label="definition.name"
                :required="definition.required"
              >
                <div class="field-with-hint">
                <NSelect
                  v-if="definition.valueType === 'ENUM'"
                  :value="attributeValue(definition.code) || null"
                  :options="definition.allowedValues.map(value => ({ label: value, value }))"
                  clearable
                  @update:value="value => setAttributeValue(definition.code, value)"
                />
                <NSelect
                  v-else-if="definition.valueType === 'BOOLEAN'"
                  :value="attributeValue(definition.code) || null"
                  :options="[{ label: '是 (true)', value: 'true' }, { label: '否 (false)', value: 'false' }]"
                  clearable
                  placeholder="请选择是或否"
                  @update:value="value => setAttributeValue(definition.code, value)"
                />
                <NInput
                  v-else-if="definition.valueType === 'INTEGER' || definition.valueType === 'DECIMAL'"
                  :value="attributeValue(definition.code)"
                  @update:value="value => setAttributeValue(definition.code, value)"
                />
                <NInput
                  v-else
                  :value="attributeValue(definition.code)"
                  :maxlength="definition.maxLength ?? undefined"
                  @update:value="value => setAttributeValue(definition.code, value)"
                />
                <small class="field-hint">{{ attributeHint(definition) }}</small>
                </div>
              </NFormItemGi>
            </NGrid>
          </section>
          <section v-if="definitionsReady && historicalAttributes.length" class="form-section">
            <h3>历史属性（只读）</h3>
            <div v-for="attribute in historicalAttributes" :key="attribute.code">
              {{ attribute.code }}：{{ attribute.value }}
            </div>
            <small class="field-hint">停用或已移除定义的属性按原值保留。</small>
          </section>

          <section class="form-section">
            <div class="section-toolbar">
              <h3>商品展示视频</h3>
              <NSpace>
                <NUpload :key="`video-${formSession}`" :disabled="pendingUploads > 0" :show-file-list="false" accept="video/mp4,video/webm,video/ogg" :custom-request="uploadVideo">
                  <NButton size="small" secondary :loading="pendingUploads > 0">
                    <template #icon><Film :size="15" /></template>
                    上传视频
                  </NButton>
                </NUpload>
                <NButton v-if="model.videoUrl" size="small" quaternary type="error" aria-label="清除展示视频" @click="model.videoUrl = null">
                  <template #icon><Trash2 :size="15" /></template>
                  清除视频
                </NButton>
              </NSpace>
            </div>
            <div class="field-with-hint">
              <NInput v-model:value="model.videoUrl" maxlength="512" placeholder="https://" clearable />
              <small class="field-hint">支持 MP4、WebM、Ogg 视频；上传文件不超过 100 MB（服务端可配置）。地址必须是 http 或 https，最多 512 个字符。首页商品卡片悬停时静音播放，详情页不会播放。</small>
            </div>
          </section>

          <section class="form-section">
            <h3>展示内容</h3>
            <NFormItem label="商品描述">
              <div class="field-with-hint">
              <NInput v-model:value="model.description" type="textarea" maxlength="4000" show-count :autosize="{ minRows: 3, maxRows: 8 }" />
              <small class="field-hint">可空，最多 4000 个字符。</small>
              </div>
            </NFormItem>
            <NFormItem label="版型与穿着感受">
              <div class="field-with-hint">
              <NInput v-model:value="model.fitSense" maxlength="255" show-count />
              <small class="field-hint">可空，最多 255 个字符。</small>
              </div>
            </NFormItem>
            <NGrid cols="1 m:3" :x-gap="16" responsive="screen">
              <NFormItemGi label="商品卖点">
                <div class="field-with-hint">
                <NDynamicInput v-model:value="model.highlights" :max="10" placeholder="商品卖点" />
                <small class="field-hint">最多 10 项，每项必填且最多 255 个字符。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="设计细节">
                <div class="field-with-hint">
                <NDynamicInput v-model:value="model.designAndExtras" :max="12" placeholder="设计细节" />
                <small class="field-hint">最多 12 项，每项必填且最多 255 个字符。</small>
                </div>
              </NFormItemGi>
              <NFormItemGi label="洗护说明">
                <div class="field-with-hint">
                <NDynamicInput v-model:value="model.careInstructions" :max="12" placeholder="洗护说明" />
                <small class="field-hint">最多 12 项，每项必填且最多 255 个字符。</small>
                </div>
              </NFormItemGi>
            </NGrid>
          </section>

          <section class="form-section">
            <div class="section-toolbar">
              <h3>面料</h3>
              <NButton size="small" secondary :disabled="model.materials.length >= 10" @click="addMaterial">添加面料</NButton>
            </div>
            <div v-for="(material, index) in model.materials" :key="index" class="material-row">
              <div class="field-with-hint">
                <NInput v-model:value="material.name" maxlength="100" placeholder="面料名称" />
                <small class="field-hint">最多 10 项；名称必填，最多 100 个字符。</small>
              </div>
              <div class="field-with-hint">
                <NInput v-model:value="material.percentage" placeholder="百分比" />
                <small class="field-hint">大于 0 且不超过 100 的十进制数，小数最多 2 位，不接受科学计数法；合计须精确为 100%。</small>
              </div>
              <NButton quaternary circle type="error" aria-label="删除面料" @click="model.materials.splice(index, 1)"><Trash2 :size="15" /></NButton>
            </div>
            <NEmpty v-if="model.materials.length === 0" description="暂无面料" size="small" />
          </section>

          <section class="form-section">
            <div class="section-toolbar">
              <h3>商品图片</h3>
              <NSpace>
                <NUpload :key="`image-${formSession}`" :disabled="model.images.length >= 12" :show-file-list="false" accept="image/jpeg,image/png,image/webp,image/gif" :custom-request="uploadImage">
                  <NButton size="small" secondary :loading="pendingUploads > 0">
                    <template #icon><ImagePlus :size="15" /></template>
                    上传图片
                  </NButton>
                </NUpload>
                <NButton size="small" secondary :disabled="model.images.length >= 12" @click="addImageUrl">添加地址</NButton>
              </NSpace>
            </div>
            <small class="field-hint">支持 JPEG、PNG、WebP、GIF；最多 12 张，有图片时必须且只能选择一张主图。</small>
            <div v-for="(image, index) in model.images" :key="index" class="image-row">
              <div class="field-with-hint">
              <NInput v-model:value="image.url" maxlength="512" placeholder="https://" />
              <small class="field-hint">图片地址必填，最多 512 个字符。</small>
              </div>
              <div class="field-with-hint">
              <NInput v-model:value="image.altText" maxlength="255" placeholder="替代文本" />
              <small class="field-hint">可空，最多 255 个字符。</small>
              </div>
              <NRadio :checked="image.primary" @update:checked="(checked: boolean) => checked && setPrimaryImage(index)">主图</NRadio>
              <div class="image-actions">
                <NButton quaternary circle aria-label="图片上移" :disabled="index === 0" @click="moveImage(index, -1)"><ArrowUp :size="15" /></NButton>
                <NButton quaternary circle aria-label="图片下移" :disabled="index === model.images.length - 1" @click="moveImage(index, 1)"><ArrowDown :size="15" /></NButton>
                <NButton quaternary circle type="error" aria-label="删除图片" @click="removeImage(index)"><Trash2 :size="15" /></NButton>
              </div>
            </div>
            <NEmpty v-if="model.images.length === 0" description="暂无图片" size="small" />
          </section>

          <section class="form-section">
            <ProductVariantEditor v-model="model.variants" :definitions="variantDefinitions" />
          </section>
        </NForm>
      </NSpin>

      <template #footer>
        <NSpace justify="end">
          <NButton :disabled="submitting" @click="requestClose">取消</NButton>
          <NButton type="primary" :loading="submitting" :disabled="pendingUploads > 0 || !definitionsReady || submitting" @click="submit">保存</NButton>
        </NSpace>
      </template>
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.form-section {
  padding: 18px 0;
  border-bottom: 1px solid #eceef1;
}

.form-section:first-child {
  padding-top: 0;
}

.form-section:last-child {
  border-bottom: 0;
}

.form-section h3 {
  margin: 0 0 14px;
  font-size: 15px;
}

.section-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.section-toolbar h3 {
  margin: 0;
}

.material-row,
.image-row {
  display: grid;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.material-row {
  grid-template-columns: minmax(180px, 1fr) 140px 34px;
  align-items: start;
}

.image-row {
  grid-template-columns: minmax(260px, 1.4fr) minmax(180px, 1fr) 70px auto;
}

.image-actions {
  display: flex;
  align-items: center;
}

.field-with-hint {
  width: 100%;
  min-width: 0;
}

.field-hint {
  display: block;
  margin-top: 5px;
  color: #8c8c8c;
  font-size: 12px;
  line-height: 1.4;
}

@media (max-width: 720px) {
  .material-row,
  .image-row {
    grid-template-columns: 1fr;
    padding-bottom: 12px;
    border-bottom: 1px solid #eceef1;
  }

  .section-toolbar {
    align-items: flex-start;
    flex-direction: column;
  }
}
</style>
