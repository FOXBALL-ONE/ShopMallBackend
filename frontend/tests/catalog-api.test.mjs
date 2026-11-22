import assert from 'node:assert/strict'
import test from 'node:test'
import { normalizeCatalogProduct, useCatalogApi } from '../app/composables/useCatalogApi.ts'

test('商品列表只请求指定页，并将真实筛选和排序交给后端', async () => {
  const calls = []
  globalThis.useHttp = () => ({
    get: async (path, query) => {
      calls.push({ path, query })
      return { list: [], pagination: { page: 3, size: 24, total_items: 2400, total_pages: 100 } }
    },
  })
  const query = { page: 3, size: 24, keyword: 'lace', category_id: 7, product_type: 'BIKINI', sort_by: 'PRICE', ascending: true }
  const result = await useCatalogApi().listProducts(query)
  assert.deepEqual(calls, [{ path: '/products', query }])
  assert.equal(result.pagination.total_items, 2400)
  assert.deepEqual(result.list, [])
})

test('主图 URL 与替代文本属于同一张 is_primary 图片', () => {
  const result = normalizeCatalogProduct({
    id: 1, name: 'Lace', status: 'ACTIVE', product_type: 'BIKINI',
    images: [
      { url: '/secondary.jpg', alt_text: 'Secondary', is_primary: false, sort_order: 0 },
      { url: '/primary.jpg', alt_text: 'Primary', is_primary: true, sort_order: 1 },
    ],
  })
  assert.equal(result.images[0], '/primary.jpg')
  assert.equal(result.image_details[0].alt_text, 'Primary')
})

test('通过类型 code 直接获取定义，保留历史停用定义', async () => {
  const calls = []
  const definition = { code: 'cup', scope: 'VARIANT', active: false }
  globalThis.useHttp = () => ({
    get: async path => {
      calls.push(path)
      return { list: [definition] }
    },
  })
  assert.deepEqual(await useCatalogApi().getDefinitions('OLD/TYPE'), [definition])
  assert.deepEqual(calls, ['/product-types/by-code/OLD%2FTYPE/attributes'])
})
