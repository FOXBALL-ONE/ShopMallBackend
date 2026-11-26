import type {
  AttributeDefinition,
  AttributeDefinitionMutation,
  Product,
  ProductCategory,
  ProductCategoryMutation,
  ProductListQuery,
  ProductMutation,
  ProductPage,
  ProductStatus,
  ProductType,
  ProductTypeMutation,
  ProductVariant,
  ProductVariantMutation,
  ProductVariantUpdateMutation,
  StockAdjustmentResponse,
  StockAdjustmentPage,
  StockMovementPage,
  Tag,
  TagMutation,
  VariantStatus,
} from '~/types/product'
import { integerNumber } from '~/utils/product-input'

type RawRecord = Record<string, any>

function normalizeVariant(value: RawRecord): ProductVariant {
  return {
    id: Number(value.id),
    sku: String(value.sku ?? ''),
    size: value.size ?? null,
    color: String(value.color ?? ''),
    price: String(value.price ?? '0.00'),
    currency: 'USD',
    warehouseVolume: Number(value.warehouse_volume ?? 0),
    salesVolume: Number(value.sales_volume ?? 0),
    displayOrder: Number(value.display_order ?? 0),
    status: value.status === 'ACTIVE' ? 'ACTIVE' : 'INACTIVE',
    optionSignature: value.option_signature,
    attributes: Array.isArray(value.attributes) ? value.attributes : [],
  }
}

function normalizeProduct(value: RawRecord): Product {
  return {
    id: Number(value.id),
    version: value.version,
    productType: String(value.product_type ?? ''),
    productTypeId: Number(value.product_type_id),
    categoryId: value.category_id == null ? null : Number(value.category_id),
    name: String(value.name ?? ''),
    status: value.status === 'ACTIVE' ? 'ACTIVE' : 'INACTIVE',
    deletedAt: value.deleted_at ?? null,
    highlights: Array.isArray(value.highlights) ? value.highlights : [],
    materials: Array.isArray(value.materials)
      ? value.materials.map((item: RawRecord) => ({ name: String(item.name ?? ''), percentage: String(item.percentage ?? '0') }))
      : [],
    images: Array.isArray(value.images)
      ? value.images.map((item: RawRecord) => ({ url: String(item.url ?? ''), altText: item.alt_text ?? null, primary: item.is_primary === true, sortOrder: Number(item.sort_order ?? 0) }))
      : [],
    videoUrl: value.video_url ?? null,
    attributes: Array.isArray(value.attributes) ? value.attributes : [],
    fitSense: value.fit_sense ?? null,
    description: value.description ?? null,
    designAndExtras: Array.isArray(value.design_and_extras) ? value.design_and_extras : [],
    careInstructions: Array.isArray(value.care_instructions) ? value.care_instructions : [],
    tagIds: Array.isArray(value.tag_ids) ? value.tag_ids.map(Number) : [],
    variants: Array.isArray(value.variants) ? value.variants.map(normalizeVariant) : [],
    createdAt: value.created_at ?? null,
    updatedAt: value.updated_at ?? null,
  }
}

function normalizeType(value: RawRecord): ProductType {
  return {
    id: Number(value.id),
    version: value.version,
    code: String(value.code ?? ''),
    name: String(value.name ?? ''),
    description: value.description ?? null,
    active: value.active !== false,
    displayOrder: Number(value.display_order ?? 0),
  }
}

function normalizeDefinition(value: RawRecord): AttributeDefinition {
  return {
    id: Number(value.id),
    version: value.version,
    code: String(value.code ?? ''),
    name: String(value.name ?? ''),
    scope: value.scope,
    valueType: value.value_type,
    required: value.required === true,
    filterable: value.filterable === true,
    allowedValues: Array.isArray(value.allowed_values) ? value.allowed_values : [],
    maxLength: value.max_length ?? null,
    displayOrder: Number(value.display_order ?? 0),
    active: value.active !== false,
    used: value.used === true,
  }
}

function normalizeDefinitions(value: RawRecord): AttributeDefinition[] {
  if (!Array.isArray(value.list)) throw new Error('属性定义列表格式无效')
  return value.list
    .map(normalizeDefinition)
    .sort((left, right) => left.displayOrder - right.displayOrder || left.id - right.id)
}

function normalizeCategory(value: RawRecord): ProductCategory {
  return {
    id: Number(value.id),
    version: value.version,
    code: String(value.code ?? ''),
    name: String(value.name ?? ''),
    description: value.description ?? null,
    parentId: value.parent_id == null ? null : Number(value.parent_id),
    displayOrder: Number(value.display_order ?? 0),
    status: value.status === 'ACTIVE' ? 'ACTIVE' : 'INACTIVE',
  }
}

function normalizeTag(value: RawRecord): Tag {
  return {
    id: Number(value.id),
    name: String(value.name ?? ''),
    description: value.description ?? null,
    color: value.color ?? null,
    sortOrder: Number(value.sort_order ?? 0),
    active: value.active !== false,
    createdAt: value.created_at ?? null,
    updatedAt: value.updated_at ?? null,
  }
}

function mutationVersion(version?: number): number {
  if (!Number.isSafeInteger(version) || version! < 0) throw new Error('缺少有效版本，请重新加载后编辑')
  return version!
}

function productFormData(input: ProductMutation, includeType: boolean, includeVariants: boolean): FormData {
  const data = new FormData()
  if (includeType) data.append('product_type_id', String(input.productTypeId))
  else data.append('version', String(mutationVersion(input.version)))
  if (input.categoryId != null) data.append('category_id', String(input.categoryId))
  data.append('name', input.name)
  data.append('status', input.status)
  data.append('highlights', JSON.stringify(input.highlights))
  data.append('materials', JSON.stringify(input.materials))
  data.append('attributes', JSON.stringify(input.attributes))
  data.append('images', JSON.stringify(input.images.map(image => ({
    url: image.url, alt_text: image.altText ?? null, primary: image.primary,
  }))))
  if (input.videoUrl?.trim()) data.append('video_url', input.videoUrl.trim())
  if (input.fitSense?.trim()) data.append('fit_sense', input.fitSense.trim())
  if (input.description?.trim()) data.append('description', input.description.trim())
  data.append('design_and_extras', JSON.stringify(input.designAndExtras))
  data.append('care_instructions', JSON.stringify(input.careInstructions))
  data.append('tag_ids', JSON.stringify(input.tagIds))
  if (includeVariants) data.append('variants', JSON.stringify(input.variants.map(variant => ({
    id: variant.id,
    sku: variant.sku,
    size: variant.size,
    color: variant.color,
    price: variant.price,
    warehouse_volume: integerNumber(variant.warehouseVolume),
    status: variant.status,
    display_order: integerNumber(variant.displayOrder),
    attributes: variant.attributes,
  }))))
  return data
}

function variantFormData(input: ProductVariantMutation, create = true): FormData {
  const data = new FormData()
  data.append('sku', input.sku)
  if (input.size?.trim()) data.append('size', input.size.trim())
  data.append('color', input.color)
  data.append('price', input.price)
  if (create) data.append('warehouse_volume', String(integerNumber(input.warehouseVolume)))
  data.append('status', input.status)
  data.append('display_order', String(integerNumber(input.displayOrder)))
  data.append('attributes', JSON.stringify(input.attributes))
  return data
}

export const useProductApi = () => {
  const runtimeConfig = useRuntimeConfig()
  const adminApiBase = (runtimeConfig.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
  const { get, post, put, patch, delete: del } = useHttp(adminApiBase)

  async function listProducts(query: ProductListQuery): Promise<ProductPage> {
    const data = await get<RawRecord>('/products', { ...query })
    return {
      list: Array.isArray(data.list) ? data.list.map(normalizeProduct) : [],
      pagination: {
        page: Number(data.pagination?.page ?? query.page),
        size: Number(data.pagination?.size ?? query.size),
        totalItems: Number(data.pagination?.total_items ?? 0),
        totalPages: Number(data.pagination?.total_pages ?? 0),
      },
    }
  }

  const getProduct = (id: number) => get<RawRecord>(`/products/${id}`).then(normalizeProduct)
  const listProductTypes = (): Promise<ProductType[]> => get<RawRecord>('/product-types').then(data => (data.list ?? []).map(normalizeType))
  const getProductTypeDefinitions = (typeId: number): Promise<AttributeDefinition[]> => get<RawRecord>(`/product-types/${typeId}/attributes`).then(normalizeDefinitions)
  const listCategories = (): Promise<ProductCategory[]> => get<RawRecord>('/product-categories').then(data => (data.list ?? []).map(normalizeCategory))

  const createProduct = (input: ProductMutation) => post<{ id: number }, FormData>('/products', productFormData(input, true, true), { payloadMode: 'json' })
  const updateProduct = (id: number, input: ProductMutation) => put<{ id: number }, FormData>(`/products/${id}`, productFormData(input, false, true), { payloadMode: 'json' })
  const createVariant = (productId: number, input: ProductVariantMutation) => post<RawRecord, FormData>(`/products/${productId}/variants`, variantFormData(input), { payloadMode: 'json' })
  const updateVariant = (variantId: number, input: ProductVariantUpdateMutation) => {
    const data = variantFormData(input, false)
    data.append('version', String(mutationVersion(input.version)))
    return put<{ variant_id: number, status: VariantStatus, version: number }, FormData>(`/products/variants/${variantId}`, data, { payloadMode: 'json' })
  }
  const deleteVariant = (variantId: number) => del(`/products/variants/${variantId}`)
  const changeVariantStatus = (variantId: number, status: VariantStatus) => patch(`/products/variants/${variantId}/status`, { status })
  const changeStatus = (id: number, status: ProductStatus) => patch(`/products/${id}/status`, { status })
  const adjustVariantStock = (variantId: number, adjustment: number, reason: string, operationKey: string, operatorId?: number): Promise<StockAdjustmentResponse> =>
    patch<RawRecord>(`/products/variants/${variantId}/stock`, { adjustment, reason: reason.trim() }, {
      headers: { 'Idempotency-Key': operationKey },
      ...(operatorId == null ? {} : { expectedAdminUserId: operatorId }),
    }).then(result => ({ variantId: result.variant_id, adjustment: result.adjustment, warehouseVolume: result.warehouse_volume }))
  const listStockAdjustments = async (variantId: number, page: number, size: number): Promise<StockAdjustmentPage> => {
    const data = await get<RawRecord>(`/products/variants/${variantId}/stock-adjustments`, { page, size })
    return {
      list: (data.list ?? []).map((item: RawRecord) => ({
        id: Number(item.id), variantId: Number(item.variant_id), operatorId: Number(item.operator_id),
        reason: String(item.reason), adjustment: Number(item.adjustment), stockBefore: Number(item.stock_before),
        stockAfter: Number(item.stock_after), createdAt: String(item.created_at),
      })),
      pagination: {
        page: Number(data.pagination?.page ?? page), size: Number(data.pagination?.size ?? size),
        totalItems: Number(data.pagination?.total_items ?? 0), totalPages: Number(data.pagination?.total_pages ?? 0),
      },
    }
  }
  const listStockMovements = async (variantId: number, page: number, size: number): Promise<StockMovementPage> => {
    const data = await get<RawRecord>(`/products/variants/${variantId}/stock-movements`, { page, size })
    return {
      list: (data.list ?? []).map((item: RawRecord) => ({
        id: Number(item.id), variantId: Number(item.variant_id), orderNo: String(item.order_no),
        quantityChange: Number(item.quantity_change), kind: String(item.kind), createdAt: String(item.created_at),
      })),
      pagination: {
        page: Number(data.pagination?.page ?? page), size: Number(data.pagination?.size ?? size),
        totalItems: Number(data.pagination?.total_items ?? 0), totalPages: Number(data.pagination?.total_pages ?? 0),
      },
    }
  }
  const changeVariantStatuses = (variantIds: number[], status: VariantStatus) =>
    patch<RawRecord>('/products/variants/batch/status', { variant_ids: variantIds, status })
  const adjustVariantStocks = (variantIds: number[], adjustment: number, reason: string, operationKey: string) =>
    patch<RawRecord>('/products/variants/batch/stock', { variant_ids: variantIds, adjustment, reason: reason.trim() }, {
      headers: { 'Idempotency-Key': operationKey },
    })
  const changeStatuses = (ids: number[], status: ProductStatus) => post<RawRecord>('/products/batch/status', { ids, status })
  const deleteProducts = (ids: number[]) => del<RawRecord>('/products/batch', { ids })
  const permanentlyDeleteProducts = (ids: number[]) => del<RawRecord>('/products/batch/permanent', { ids })
  const restoreProduct = (id: number) => post(`/products/${id}/restore`)

  const createProductType = (input: ProductTypeMutation) => post('/product-types', {
    code: input.code,
    name: input.name,
    description: input.description,
    active: input.active,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
  })
  const updateProductType = (id: number, input: ProductTypeMutation) => put(`/product-types/${id}`, {
    version: mutationVersion(input.version),
    code: input.code,
    name: input.name,
    description: input.description,
    active: input.active,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
  })
  const deleteProductType = (id: number) => del(`/product-types/${id}`)

  const createAttributeDefinition = (typeId: number, input: AttributeDefinitionMutation) => post(`/product-types/${typeId}/attributes`, {
    code: input.code,
    name: input.name,
    scope: input.scope,
    value_type: input.valueType,
    required: input.required,
    filterable: input.filterable,
    allowed_values: input.allowedValues,
    max_length: input.valueType === 'STRING' && input.maxLength ? integerNumber(input.maxLength, '1', '1000') : null,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
    active: input.active,
  })
  const updateAttributeDefinition = (id: number, input: AttributeDefinitionMutation) => put(`/attribute-definitions/${id}`, {
    version: mutationVersion(input.version),
    code: input.code,
    name: input.name,
    scope: input.scope,
    value_type: input.valueType,
    required: input.required,
    filterable: input.filterable,
    allowed_values: input.allowedValues,
    max_length: input.valueType === 'STRING' && input.maxLength ? integerNumber(input.maxLength, '1', '1000') : null,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
    active: input.active,
  })
  const deleteAttributeDefinition = (id: number) => del(`/attribute-definitions/${id}`)

  const createCategory = (input: ProductCategoryMutation) => post('/product-categories', {
    code: input.code,
    name: input.name,
    description: input.description,
    parent_id: input.parentId,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
    status: input.status,
  })
  const updateCategory = (id: number, input: ProductCategoryMutation) => put(`/product-categories/${id}`, {
    version: mutationVersion(input.version),
    code: input.code,
    name: input.name,
    description: input.description,
    parent_id: input.parentId,
    display_order: integerNumber(input.displayOrder, '0', '1000000'),
    status: input.status,
  })
  const deleteCategory = (id: number) => del(`/product-categories/${id}`)

  const listTags = (): Promise<Tag[]> => get<RawRecord>('/tags').then(data => (data.list ?? []).map(normalizeTag))
  const tagPayload = (input: TagMutation) => ({
    name: input.name,
    description: input.description,
    color: input.color,
    sort_order: input.sortOrder,
    active: input.active,
  })
  const createTag = (input: TagMutation) => post('/tags', tagPayload(input))
  const updateTag = (id: number, input: TagMutation) => put(`/tags/${id}`, tagPayload(input))
  const deleteTag = (id: number) => del(`/tags/${id}`)
  const uploadImages = (files: File[]) => {
    const data = new FormData()
    files.forEach(file => data.append('files', file))
    return post<RawRecord, FormData>('/product-images', data, { payloadMode: 'json' }).then(result =>
      (result.list ?? []).map((item: RawRecord) => ({ stableUrl: String(item.stable_url), fileName: String(item.file_name ?? '') })))
  }
  const uploadVideos = (files: File[]) => {
    const data = new FormData()
    files.forEach(file => data.append('files', file))
    return post<RawRecord, FormData>('/product-videos', data, { payloadMode: 'json' }).then(result =>
      (result.list ?? []).map((item: RawRecord) => ({ stableUrl: String(item.stable_url), fileName: String(item.file_name ?? '') })))
  }

  return {
    listProducts,
    getProduct,
    listProductTypes,
    getProductTypeDefinitions,
    listCategories,
    createProduct,
    updateProduct,
    createVariant,
    updateVariant,
    deleteVariant,
    changeVariantStatus,
    changeStatus,
    adjustVariantStock,
    listStockAdjustments,
    listStockMovements,
    changeVariantStatuses,
    adjustVariantStocks,
    changeStatuses,
    deleteProducts,
    permanentlyDeleteProducts,
    restoreProduct,
    createProductType,
    updateProductType,
    deleteProductType,
    createAttributeDefinition,
    updateAttributeDefinition,
    deleteAttributeDefinition,
    createCategory,
    updateCategory,
    deleteCategory,
    listTags,
    createTag,
    updateTag,
    deleteTag,
    uploadImages,
    uploadVideos,
  }
}
