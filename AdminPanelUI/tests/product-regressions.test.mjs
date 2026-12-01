import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'

const require = createRequire(import.meta.url)
const ts = require('typescript')
const vue = require('vue')
const root = new URL('../app/', import.meta.url)
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const tick = async () => { await vue.nextTick(); await Promise.resolve(); await vue.nextTick() }
const plain = value => JSON.parse(JSON.stringify(value))

// Execute the real setup/API code with Vue reactivity and deferred HTTP responses.
// No Nuxt server, browser, database, or network is needed.
function load(relative, {
  api = {}, props = {}, http = {}, cookies = {}, sessionStorage = { getItem: () => null, removeItem() {} },
  localStorage = memoryStore(), navigator = lockManager(), query = {}, expose = '', emit = () => {},
  fetch, confirm = () => {},
} = {}) {
  let source = readFileSync(new URL(relative, root), 'utf8')
  if (relative.endsWith('.vue')) source = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
  source = source.replaceAll('import.meta.client', 'true').replaceAll('import.meta.server', 'false')
  const code = ts.transpileModule(`${source}\n${expose ? `exports.exposed = { ${expose} };` : ''}`, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const messages = []
  const message = Object.fromEntries(['error', 'warning', 'success'].map(key => [key, value => messages.push(value)]))
  const scope = vue.effectScope()
  const exports = {}
  const context = {
    exports, FormData, File, Headers, atob, console, crypto: globalThis.crypto, setTimeout, clearTimeout, sessionStorage, localStorage, navigator,
    ...vue, onMounted: () => {}, onBeforeUnmount: () => {},
    defineProps: () => props, defineEmits: () => emit, defineModel: () => props.model,
    definePageMeta: () => {}, useProductApi: () => api,
    useRoute: () => ({ query }), createError: error => Object.assign(new Error(error.statusMessage), error),
    useRuntimeConfig: () => ({ public: {} }), useHttp: () => http,
    useCookie: name => cookies[name] ?? vue.ref(null),
    useDeleteConfirmation: () => ({ confirmDeleteRequest() {} }),
    require: name => {
      if (name === 'vue') return { ...vue, onMounted: () => {}, onBeforeUnmount: () => {} }
      if (name === 'naive-ui') return { useMessage: () => message, useDialog: () => ({ warning: confirm }), createDiscreteApi: () => ({ message }) }
      if (name === 'ofetch') return { createFetch: () => fetch }
      if (name === '@lucide/vue') return {}
      if (name.startsWith('~/')) return load(`${name.slice(2)}.ts`).exports
      throw new Error(`Unexpected import: ${name}`)
    },
  }
  scope.run(() => vm.runInNewContext(code, context, { filename: fileURLToPath(new URL(relative, root)) }))
  return { ...exports.exposed, exports, messages, stop: () => scope.stop() }
}

function lockManager() {
  const locks = new Map()
  return { locks: { request(key, perform) {
    const done = (locks.get(key) ?? Promise.resolve()).then(perform)
    locks.set(key, done.catch(() => {}))
    return done
  } } }
}

function memoryStore() {
  const storage = new Map()
  return {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key),
  }
}

test('late edit detail cannot replace an already opened create form', async t => {
  const request = deferred()
  const page = load('pages/products/index.vue', {
    api: { getProduct: () => request.promise },
    expose: 'openEdit, openCreate, editingProduct, drawerOpen',
  })
  t.after(page.stop)
  const edit = page.openEdit({ id: 7 })
  page.openCreate()
  request.resolve({ id: 7, name: 'old target' })
  await edit
  assert.equal(page.editingProduct.value, null)
  assert.equal(page.drawerOpen.value, true)
})

test('metadata definitions keep the latest selected type despite reverse completion', async t => {
  const first = deferred(), second = deferred()
  const page = load('pages/product-metadata/index.vue', {
    api: { getProductTypeDefinitions: id => id === 1 ? first.promise : second.promise },
    expose: 'selectedTypeId, definitions, definitionsLoading',
  })
  t.after(page.stop)
  page.selectedTypeId.value = 1
  await tick()
  page.selectedTypeId.value = 2
  await tick()
  second.resolve([{ id: 22 }])
  await tick()
  first.resolve([{ id: 11 }])
  await tick()
  assert.equal(page.definitions.value[0].id, 22)
  assert.equal(page.definitionsLoading.value, false)
})

test('product aggregate serializes snake_case and carries version only on update', async () => {
  const calls = []
  const capture = async (...args) => { calls.push(args); return { id: 1 } }
  const { exports } = load('composables/useProductApi.ts', { http: { post: capture, put: capture } })
  const api = exports.useProductApi()
  const input = {
    version: 9, productTypeId: 2, name: 'Test', status: 'INACTIVE',
    highlights: [], materials: [], attributes: [], tagIds: [], designAndExtras: [], careInstructions: [],
    images: [{ url: 'https://example.test/a.png', altText: 'Photo', primary: true }],
    variants: [{ sku: 'A', color: 'black', price: '1.23', warehouseVolume: '4', displayOrder: '2', status: 'ACTIVE', attributes: [] }],
  }
  await api.createProduct(input)
  await api.updateProduct(1, input)
  const create = calls[0][1], update = calls[1][1]
  assert.equal(create.has('version'), false)
  assert.equal(update.get('version'), '9')
  assert.deepEqual(JSON.parse(create.get('images')), [{ url: 'https://example.test/a.png', alt_text: 'Photo', primary: true }])
  const variant = JSON.parse(create.get('variants'))[0]
  assert.equal(variant.warehouse_volume, 4)
  assert.equal(variant.display_order, 2)
  assert.equal('warehouseVolume' in variant, false)
})

const definition = (overrides = {}) => ({
  id: 1, version: 2, code: 'custom', name: '属性', scope: 'PRODUCT', valueType: 'STRING',
  required: false, filterable: false, allowedValues: [], maxLength: null, displayOrder: 0, active: true, used: false,
  ...overrides,
})
const variant = (overrides = {}) => ({
  sku: 'SKU-A', size: null, color: 'black', price: '1.20',
  warehouseVolume: '0', displayOrder: '0', status: 'ACTIVE', attributes: [], ...overrides,
})
const product = (overrides = {}) => ({
  id: 7, version: 4, productTypeId: 1, name: '商品', status: 'INACTIVE',
  highlights: [], materials: [], images: [], attributes: [], tagIds: [],
  designAndExtras: [], careInstructions: [],
  variants: [variant({ id: 10, warehouseVolume: 5, displayOrder: 0 })],
  ...overrides,
})
function drawer(options = {}) {
  const props = vue.reactive({ open: true, product: null, productTypes: [{ id: 1, active: true }], categories: [], tags: [], ...options.props })
  const emitted = []
  return {
    ...load('components/ProductFormDrawer.vue', {
      ...options, props, emit: (...args) => emitted.push(args),
      api: { getProductTypeDefinitions: async () => [], ...options.api },
      expose: 'model, attributeValues, definitions, submit, requestClose, formRef, formTarget, formSession, submitting, versionConflict, reloadConflictingProduct, conflictingFields, conflictDraft, pendingUploads, definitionsReady, definitionsError, definitionsLoading, loadDefinitions, validateDynamicFields, uploadImage, uploadVideo',
    }),
    props, emitted,
  }
}

test('reverse edit responses and stale errors cannot replace the latest target or clear its spinner', async t => {
  const first = deferred(), second = deferred()
  const page = load('pages/products/index.vue', {
    api: { getProduct: id => id === 1 ? first.promise : second.promise },
    expose: 'openEdit, editingProduct, detailLoadingId',
  })
  t.after(page.stop)
  const a = page.openEdit({ id: 1 }), b = page.openEdit({ id: 2 })
  first.reject(new Error('old request'))
  await a
  assert.equal(page.detailLoadingId.value, 2)
  assert.equal(page.messages.length, 0)
  second.resolve({ id: 2 })
  await b
  assert.equal(page.editingProduct.value.id, 2)
})

test('required definitions cannot be bypassed while loading or after failure; retry restores saving', async t => {
  const first = deferred()
  let calls = 0, saves = 0
  const form = drawer({
    api: {
      getProductTypeDefinitions: () => ++calls === 1 ? first.promise : Promise.resolve([]),
      createProduct: async () => { saves++ },
    },
  })
  t.after(form.stop)
  form.model.name = '新商品'
  form.model.variants.push(variant())
  await form.submit()
  assert.equal(saves, 0)
  first.reject(new Error('offline'))
  await tick()
  assert.match(form.definitionsError.value, /offline/)
  assert.equal(form.definitionsReady.value, false)
  await form.submit()
  assert.equal(saves, 0)
  await form.loadDefinitions(1)
  assert.equal(form.definitionsReady.value, true)
  await form.submit()
  assert.equal(saves, 1)
})

test('retrying the same attribute type keeps the last definitions visible until replacement succeeds', async t => {
  const retry = deferred()
  let calls = 0
  const form = drawer({
    api: {
      getProductTypeDefinitions: () => ++calls === 1 ? Promise.resolve([definition({ code: 'kept' })]) : retry.promise,
    },
  })
  t.after(form.stop)
  await tick()
  assert.equal(form.definitionsReady.value, true)
  form.loadDefinitions(1)
  await tick()
  assert.equal(form.definitions.value.length, 1)
  retry.reject(new Error('offline'))
  await tick()
  assert.equal(form.definitions.value[0].code, 'kept')
  assert.equal(form.definitionsReady.value, false)
  assert.match(form.definitionsError.value, /offline/)
})

for (const kind of ['Image', 'Video']) {
  for (const fails of [false, true]) {
    test(`old ${kind.toLowerCase()} upload ${fails ? 'failure' : 'success'} cannot affect the next session or its upload count`, async t => {
      const old = deferred(), current = deferred()
      let call = 0, callbacks = 0
      const apiName = kind === 'Image' ? 'uploadImages' : 'uploadVideos'
      const form = drawer({ api: { [apiName]: () => ++call === 1 ? old.promise : current.promise } })
      t.after(form.stop)
      await tick()
      const options = () => ({
        file: { file: new File(['x'], kind === 'Image' ? 'x.png' : 'x.mp4', { type: kind === 'Image' ? 'image/png' : 'video/mp4' }) },
        onFinish: () => callbacks++, onError: () => callbacks++,
      })
      const previous = form[`upload${kind}`](options())
      form.props.open = false
      form.props.open = true
      const next = form[`upload${kind}`](options())
      assert.equal(form.pendingUploads.value, 1)
      if (fails) old.reject(new Error('old upload failed'))
      else old.resolve([{ stableUrl: 'https://example.test/old' }])
      await previous
      assert.equal(form.pendingUploads.value, 1)
      assert.equal(form.model.images.length, 0)
      assert.equal(form.model.videoUrl, null)
      assert.equal(callbacks, 0)
      assert.equal(form.messages.length, 0)
      current.resolve([{ stableUrl: 'https://example.test/current' }])
      await next
      assert.equal(form.pendingUploads.value, 0)
      assert.equal(callbacks, 1)
      if (kind === 'Image') assert.equal(form.model.images[0].url, 'https://example.test/current')
      else assert.equal(form.model.videoUrl, 'https://example.test/current')
    })
  }
}

test('form save uses its original ID/version and retains disabled product and SKU attributes verbatim', async t => {
  let saved
  const form = drawer({
    props: { product: product({
      attributes: [{ code: 'retired', value: '  old exact value  ' }, { code: 'custom', value: 'before' }],
      variants: [variant({ id: 10, warehouseVolume: 5, displayOrder: 0, attributes: [{ code: 'old_sku', value: ' 1.2300 ' }] })],
    }) },
    api: {
      getProductTypeDefinitions: async () => [definition(), definition({ code: 'retired', active: false })],
      updateProduct: async (id, input) => { saved = { id, input } },
    },
  })
  t.after(form.stop)
  await tick()
  form.props.product = product({ id: 99, version: 99 })
  form.attributeValues.custom = '  after  '
  await form.submit()
  assert.equal(saved.id, 7)
  assert.equal(saved.input.version, 4)
  assert.deepEqual(plain(saved.input.attributes), [
    { code: 'retired', value: '  old exact value  ' }, { code: 'custom', value: 'after' },
  ])
  assert.deepEqual(plain(saved.input.variants[0].attributes), [{ code: 'old_sku', value: ' 1.2300 ' }])
})

test('unchanged existing SKU specs may keep missing later-required attributes, while new specs stay strict', async t => {
  const form = drawer({
    props: { product: product() },
    api: {
      getProductTypeDefinitions: async () => [definition({
        code: 'finish', name: '表面处理', scope: 'VARIANT', required: true,
      })],
    },
  })
  t.after(form.stop)
  await tick()

  assert.equal(form.validateDynamicFields(), null)
  form.model.variants[0].color = 'blue'
  assert.match(form.validateDynamicFields(), /表面处理/)
})

test('an inventory version conflict keeps the draft and updates the baseline without overwriting remote edits', async t => {
  const attempts = []
  const form = drawer({
    props: { product: product() },
    api: {
      getProduct: async () => product({ version: 5, description: '后台最新描述' }),
      updateProduct: async (id, input) => {
        attempts.push({ id, version: input.version, name: input.name, description: input.description })
        if (attempts.length === 1) throw { statusCode: 409 }
      },
    },
  })
  t.after(form.stop)
  await tick()
  form.model.name = '保留草稿'
  await form.submit()
  assert.equal(form.versionConflict.value, true)
  assert.equal(form.model.name, '保留草稿')
  assert.equal(form.submitting.value, false)
  assert.deepEqual(form.emitted, [])
  await form.submit()
  assert.deepEqual(attempts, [{ id: 7, version: 4, name: '保留草稿', description: null }])

  await form.reloadConflictingProduct()
  await tick()
  assert.equal(form.versionConflict.value, false)
  await form.submit()
  assert.deepEqual(attempts[1], { id: 7, version: 5, name: '保留草稿', description: '后台最新描述' })
  assert.deepEqual(form.emitted, [['submitted'], ['update:open', false]])
})

test('a conflicting field starts with the latest edit and retains the previous draft for comparison', async t => {
  const form = drawer({
    props: { product: product() },
    api: {
      getProduct: async () => product({ version: 5, name: '后台新名称' }),
      updateProduct: async () => { throw { statusCode: 409 } },
    },
  })
  t.after(form.stop)
  await tick()
  form.model.name = '我的草稿名称'
  await form.submit()
  await form.reloadConflictingProduct()
  assert.equal(form.model.name, '后台新名称')
  assert.deepEqual(plain(form.conflictingFields.value), ['商品名称'])
  assert.match(form.conflictDraft.value, /我的草稿名称/)
})

test('closing a conflicting draft requires confirmation, and repeated conflicts keep prior drafts', async t => {
  const confirmations = []
  let version = 4
  const form = drawer({
    props: { product: product() },
    confirm: options => confirmations.push(options),
    api: {
      getProduct: async () => product({ version: ++version, name: `后台第 ${version} 版`, variants: [variant({ id: 10, warehouseVolume: version + 2 })] }),
      updateProduct: async () => { throw { statusCode: 409 } },
    },
  })
  t.after(form.stop)
  await tick()
  form.model.name = '一次草稿'
  await form.submit()
  form.requestClose()
  assert.equal(confirmations.length, 1)
  assert.deepEqual(form.emitted, [])
  await form.reloadConflictingProduct()
  form.model.name = '二次草稿'
  await form.submit()
  await form.reloadConflictingProduct()
  assert.match(form.conflictDraft.value, /一次草稿/)
  assert.match(form.conflictDraft.value, /二次草稿/)
  assert.equal(form.model.name, '后台第 6 版')
  assert.equal(form.model.variants[0].warehouseVolume, '8')
  form.requestClose()
  confirmations[1].onPositiveClick()
  assert.deepEqual(form.emitted, [['update:open', false]])
})

test('a different product type leaves the conflicted draft intact and blocks saving the old schema', async t => {
  let attempts = 0
  const form = drawer({
    props: { product: product() },
    api: {
      getProduct: async () => product({ version: 5, productTypeId: 2, name: '最新商品' }),
      updateProduct: async () => { attempts++; throw { statusCode: 409 } },
    },
  })
  t.after(form.stop)
  await tick()
  form.model.name = '旧类型草稿'
  await form.submit()
  await form.reloadConflictingProduct()
  await form.submit()
  assert.equal(attempts, 1)
  assert.equal(form.versionConflict.value, true)
  assert.equal(form.model.name, '旧类型草稿')
  assert.match(form.messages.at(-1), /商品类型已变化/)
})

test('dashboard low-stock query is applied, bounded and preserved during rejected filter input', async t => {
  const calls = []
  const page = load('pages/products/index.vue', {
    query: { low_stock: 'true', low_stock_threshold: '0' },
    api: { listProducts: async query => {
      calls.push(plain(query))
      return { list: [product()], pagination: { totalItems: 1, totalPages: 1 } }
    } },
    expose: 'filters, search, pagination, products, appliedLowStockThreshold',
  })
  t.after(page.stop)
  await page.search()
  assert.equal(calls[0].low_stock, true)
  assert.equal(calls[0].low_stock_threshold, 0)
  assert.equal(calls[0].status, 'ACTIVE')
  assert.equal(calls[0].deleted, false)
  page.filters.lowStockThreshold = '1000001'
  await page.search()
  assert.equal(calls.length, 1)
  assert.equal(page.products.value.length, 1)
  assert.equal(page.pagination.totalItems, 1)
  assert.match(page.messages.at(-1), /0 至 1000000/)
  assert.equal(page.appliedLowStockThreshold.value, 0)
})

test('a late 409 from a previous edit cannot block the current drawer', async t => {
  const save = deferred()
  const form = drawer({ props: { product: product() }, api: { updateProduct: () => save.promise } })
  t.after(form.stop)
  await tick()
  const saving = form.submit()
  await tick()
  form.props.open = false
  form.props.product = null
  form.props.open = true
  save.reject({ statusCode: 409 })
  await saving
  assert.equal(form.versionConflict.value, false)
  assert.equal(form.messages.length, 0)
})

test('reopen while validation is pending cancels old save before issuing HTTP', async t => {
  const validation = deferred()
  let saves = 0
  const form = drawer({ api: { createProduct: async () => { saves++ } } })
  t.after(form.stop)
  await tick()
  form.model.name = 'old'
  form.model.variants.push(variant())
  form.formRef.value = { validate: () => validation.promise, restoreValidation() {} }
  const saving = form.submit()
  form.props.open = false
  form.props.open = true
  validation.resolve()
  await saving
  assert.equal(saves, 0)
  assert.equal(form.submitting.value, false)
  assert.equal(form.model.name, '')
})

test('late save completion does not close a new drawer session or reset its submission flag', async t => {
  const save = deferred()
  let calls = 0
  const form = drawer({ api: { createProduct: () => { calls++; return save.promise } } })
  t.after(form.stop)
  await tick()
  form.model.name = 'old'
  form.model.variants.push(variant())
  const saving = form.submit()
  await tick()
  await form.submit()
  assert.equal(calls, 1)
  form.props.open = false
  form.props.open = true
  form.submitting.value = true
  save.resolve()
  await saving
  assert.equal(form.submitting.value, true)
  assert.deepEqual(form.emitted, [['submitted']])
})

test('type change rejects old definitions and clears incompatible form attributes', async t => {
  const old = deferred(), current = deferred()
  const form = drawer({ api: { getProductTypeDefinitions: id => id === 1 ? old.promise : current.promise } })
  t.after(form.stop)
  form.attributeValues.custom = 'old'
  form.model.variants.push(variant({ attributes: [{ code: 'custom', value: 'old' }] }))
  form.model.productTypeId = 2
  old.resolve([definition()])
  await tick()
  assert.equal(form.definitionsReady.value, false)
  assert.equal(form.definitionsLoading.value, true)
  current.resolve([])
  await tick()
  assert.equal(form.definitionsReady.value, true)
  assert.equal(Object.keys(form.attributeValues).length, 0)
  assert.equal(form.model.variants[0].attributes.length, 0)
})

test('required booleans have a real unset state, explicit false is submitted for product and variant', async t => {
  let saved
  const form = drawer({ api: { createProduct: async input => { saved = input }, getProductTypeDefinitions: async () => [
    definition({ code: 'product_bool', valueType: 'BOOLEAN', required: true }),
    definition({ code: 'variant_bool', valueType: 'BOOLEAN', scope: 'VARIANT', required: true }),
  ] } })
  t.after(form.stop)
  await tick()
  form.model.name = '商品'
  form.model.variants.push(variant())
  assert.match(form.validateDynamicFields(), /true.*false/)
  form.attributeValues.product_bool = 'false'
  assert.match(form.validateDynamicFields(), /SKU.*true.*false/)
  form.model.variants[0].attributes.push({ code: 'variant_bool', value: 'false' })
  assert.equal(form.validateDynamicFields(), null)
  await form.submit()
  assert.deepEqual(plain(saved.attributes), [{ code: 'product_bool', value: 'false' }])
  assert.deepEqual(plain(saved.variants[0].attributes), [{ code: 'variant_bool', value: 'false' }])
})

test('SKU editor enforces 200 maximum for both create and copy and removes retired attributes from copies', t => {
  const model = vue.ref([variant({ id: 1, warehouseVolume: '5', attributes: [
    { code: 'active', value: 'a' }, { code: 'retired', value: 'old' },
  ] })])
  const editor = load('components/ProductVariantEditor.vue', {
    props: { model, definitions: [definition({ code: 'active' })] }, expose: 'addVariant',
  })
  t.after(editor.stop)
  editor.addVariant(model.value[0])
  assert.equal(model.value[1].id, undefined)
  assert.equal(model.value[1].warehouseVolume, '0')
  assert.deepEqual(plain(model.value[1].attributes), [{ code: 'active', value: 'a' }])
  for (let i = 0; i < 210; i++) editor.addVariant()
  editor.addVariant(model.value[0])
  assert.equal(model.value.length, 200)
})

test('form validation rejects 201 SKUs and exact precision/range violations', async t => {
  const form = drawer()
  t.after(form.stop)
  await tick()
  form.model.name = '商品'
  form.model.variants = Array.from({ length: 201 }, (_, index) => variant({ sku: `S-${index}` }))
  assert.match(form.validateDynamicFields(), /200/)
  form.model.variants = [variant({ warehouseVolume: '2147483648' })]
  assert.match(form.validateDynamicFields(), /2147483647/)
  form.model.variants[0].warehouseVolume = '0'
  form.model.variants[0].price = '1.001'
  assert.match(form.validateDynamicFields(), /小数部分最多 2 位/)
})

test('pure numeric rules preserve Long and arbitrary decimal precision without Number coercion', () => {
  const { exports: tools } = load('utils/product-input.ts')
  assert.equal(tools.integerInRange('9223372036854775807', tools.LONG_MIN, tools.LONG_MAX), true)
  assert.equal(tools.integerInRange('9223372036854775808', tools.LONG_MIN, tools.LONG_MAX), false)
  assert.equal(tools.integerInRange('-9223372036854775808', tools.LONG_MIN, tools.LONG_MAX), true)
  assert.equal(tools.integerInRange('-9223372036854775809', tools.LONG_MIN, tools.LONG_MAX), false)
  for (const invalid of ['', '1e3', '1.0', 'NaN', 'Infinity', '1 2']) {
    assert.equal(tools.integerInRange(invalid, tools.LONG_MIN, tools.LONG_MAX), false, invalid)
  }
  const decimal = definition({ valueType: 'DECIMAL' })
  assert.equal(tools.validateAttribute(decimal, '9007199254740993.123456789012345678901'), null)
  for (const invalid of ['1e30', '0x20', 'Infinity', '1,23', '.']) assert.notEqual(tools.validateAttribute(decimal, invalid), null)
  assert.equal(tools.fixedPrice('00000001.2'), '1.20')
  assert.equal(tools.fixedPrice('99999999.99'), '99999999.99')
  for (const invalid of ['0', '0.00', '1.005', '100000000', '1e2', '-1']) assert.equal(tools.validPrice(invalid), false)
  assert.equal(tools.validMaterialPercentages(['33.33', '66.67']), true)
  assert.equal(tools.validMaterialPercentages(['33.333333333333333333', '66.666666666666666667']), false)
  assert.equal(tools.validMaterialPercentages(['99.999999999999999999']), false)
  assert.equal(tools.validMaterialPercentages(['50.00001', '50']), false)
  assert.equal(tools.validMaterialPercentages(['1e2']), false)
})

test('metadata stale failure cannot clear new definitions; null selection invalidates requests', async t => {
  const first = deferred(), second = deferred(), third = deferred()
  const page = load('pages/product-metadata/index.vue', {
    api: { getProductTypeDefinitions: id => id === 1 ? first.promise : id === 2 ? second.promise : third.promise },
    expose: 'selectedTypeId, definitions, definitionsLoading, definitionsError',
  })
  t.after(page.stop)
  page.selectedTypeId.value = 1
  page.selectedTypeId.value = 2
  second.resolve([{ id: 22 }])
  await tick()
  first.reject(new Error('stale'))
  await tick()
  assert.equal(page.definitions.value[0].id, 22)
  assert.equal(page.definitionsError.value, '')
  page.selectedTypeId.value = 3
  page.selectedTypeId.value = null
  third.resolve([{ id: 33 }])
  await tick()
  assert.equal(page.definitions.value.length, 0)
  assert.equal(page.definitionsLoading.value, false)
})

test('switching attribute type clears maxLength; used definition can be disabled with fixed version/target', async t => {
  let saved
  const page = load('pages/product-metadata/index.vue', {
    api: {
      getProductTypeDefinitions: async () => [],
      updateAttributeDefinition: async (id, input) => { saved = { id, input } },
    },
    expose: 'selectedTypeId, openEditDefinition, definitionForm, editingDefinitionUsed, submitDefinition',
  })
  t.after(page.stop)
  page.selectedTypeId.value = 1
  await tick()
  page.openEditDefinition(definition({ id: 5, version: 8, used: true, maxLength: 10 }))
  assert.equal(page.editingDefinitionUsed.value, true)
  page.selectedTypeId.value = 2
  await tick()
  assert.equal(page.editingDefinitionUsed.value, true)
  page.definitionForm.active = false
  await page.submitDefinition()
  assert.equal(saved.id, 5)
  assert.equal(saved.input.version, 8)
  assert.equal(saved.input.active, false)
  page.definitionForm.valueType = 'INTEGER'
  assert.equal(page.definitionForm.maxLength, null)
  page.definitionForm.valueType = 'STRING'
  assert.equal(page.definitionForm.maxLength, null)
})

test('new attribute remains attached to its opening type after background selection changes', async t => {
  let target
  const page = load('pages/product-metadata/index.vue', {
    api: { getProductTypeDefinitions: async () => [], createAttributeDefinition: async id => { target = id } },
    expose: 'selectedTypeId, openCreateDefinition, definitionForm, submitDefinition',
  })
  t.after(page.stop)
  page.selectedTypeId.value = 1
  await tick()
  page.openCreateDefinition()
  Object.assign(page.definitionForm, { code: 'new_code', name: '新属性' })
  page.selectedTypeId.value = 2
  await tick()
  await page.submitDefinition()
  assert.equal(target, 1)
})

test('all metadata create/update endpoints omit/send version and sanitize max_length', async () => {
  const calls = []
  const capture = async (path, body) => { calls.push({ path, body }); return {} }
  const { exports } = load('composables/useProductApi.ts', { http: { post: capture, put: capture } })
  const api = exports.useProductApi()
  const common = { version: 12, code: 'test', name: 'Test', displayOrder: '1000000' }
  await api.createProductType({ ...common, active: true })
  await api.updateProductType(1, { ...common, active: true })
  await api.createCategory({ ...common, status: 'ACTIVE' })
  await api.updateCategory(2, { ...common, status: 'ACTIVE' })
  await api.createAttributeDefinition(1, { ...common, valueType: 'INTEGER', maxLength: '5', allowedValues: [] })
  await api.updateAttributeDefinition(3, { ...common, valueType: 'INTEGER', maxLength: '5', allowedValues: [] })
  for (const index of [0, 2, 4]) assert.equal('version' in calls[index].body, false)
  for (const index of [1, 3, 5]) assert.equal(calls[index].body.version, 12)
  assert.equal(calls[4].body.max_length, null)
  assert.equal(calls[5].body.max_length, null)
  assert.equal(calls[0].body.display_order, 1000000)
  assert.throws(() => api.updateProductType(1, { ...common, version: undefined }), /版本/)
})

test('aggregate SKU updates satisfy the required stock field while independent stock adjustments own the value', async () => {
  const calls = []
  const raw = { ...product(), version: 17, product_type_id: 1 }
  const { exports } = load('composables/useProductApi.ts', {
    http: {
      get: async path => path === '/products/7' ? raw : { list: [{ ...raw, value_type: 'STRING' }] },
      put: async (path, body) => { calls.push({ path, body }); return {} },
    },
  })
  const api = exports.useProductApi()
  assert.equal((await api.getProduct(7)).version, 17)
  assert.equal((await api.listProductTypes())[0].version, 17)
  assert.equal((await api.listCategories())[0].version, 17)
  assert.equal((await api.getProductTypeDefinitions(1))[0].version, 17)
  const input = { ...product(), variants: [variant({ id: 10, warehouseVolume: '999' }), variant({ sku: 'NEW', warehouseVolume: '12' })] }
  await api.updateProduct(7, input)
  const variants = JSON.parse(calls[0].body.get('variants'))
  assert.equal(variants[0].warehouse_volume, 999)
  assert.equal(variants[1].warehouse_volume, 12)
  await api.updateVariant(10, variant({ id: 10, version: 17 }))
  assert.equal(calls[1].body.has('warehouse_volume'), false)
  assert.equal(calls[1].body.get('version'), '17')
})

test('independent SKU updates require the loaded aggregate version and return its next version', async () => {
  const calls = []
  const next = { variant_id: 10, status: 'ACTIVE', version: 18 }
  const { exports } = load('composables/useProductApi.ts', {
    http: { put: async (path, body) => { calls.push({ path, body }); return next } },
  })
  const api = exports.useProductApi()
  for (const version of [undefined, -1, 1.5, Number.NaN]) {
    assert.throws(() => api.updateVariant(10, variant({ version })), /缺少有效版本/)
  }
  assert.equal(calls.length, 0)
  assert.equal(await api.updateVariant(10, variant({ version: 17 })), next)
  assert.equal(calls[0].path, '/products/variants/10')
  assert.equal(calls[0].body.get('version'), '17')
  assert.equal(calls[0].body.has('warehouse_volume'), false)
})

test('attribute definition loading distinguishes an empty list from a missing list', async () => {
  let data = {}
  const { exports } = load('composables/useProductApi.ts', { http: { get: async () => data } })
  const api = exports.useProductApi()
  await assert.rejects(api.getProductTypeDefinitions(1), /属性定义列表/)
  data = { list: [] }
  assert.deepEqual(plain(await api.getProductTypeDefinitions(1)), [])
})

test('attribute definitions are returned in display order with ID tie breaking', async () => {
  const { exports } = load('composables/useProductApi.ts', {
    http: {
      get: async () => ({
        list: [
          { id: 9, version: 1, code: 'later', name: '后', scope: 'PRODUCT', value_type: 'STRING', display_order: 2 },
          { id: 8, version: 1, code: 'first', name: '先', scope: 'PRODUCT', value_type: 'STRING', display_order: 1 },
          { id: 7, version: 1, code: 'same', name: '同序', scope: 'PRODUCT', value_type: 'STRING', display_order: 1 },
        ],
      }),
    },
  })
  const api = exports.useProductApi()
  assert.deepEqual((await api.getProductTypeDefinitions(1)).map(item => item.id), [7, 8, 9])
})

test('tag mutations send snake_case without leaking model field names', async () => {
  const calls = []
  const capture = async (path, query) => { calls.push({ path, query }); return {} }
  const { exports } = load('composables/useProductApi.ts', { http: { post: capture, put: capture } })
  const api = exports.useProductApi()
  const input = { name: 'Tag', description: 'Example', color: '#123456', sortOrder: 2, active: false }
  await api.createTag(input)
  await api.updateTag(7, input)
  const query = { name: 'Tag', description: 'Example', color: '#123456', sort_order: 2, active: false }
  assert.deepEqual(plain(calls), [{ path: '/tags', query }, { path: '/tags/7', query }])
})

test('stock endpoints send the same operation header for single and batch adjustments', async () => {
  const calls = []
  const { exports } = load('composables/useProductApi.ts', {
    http: {
      get: async (path, query) => {
        calls.push({ path, query })
        return { list: [{ id: 1, variant_id: 10, operator_id: 6, reason: '盘点', adjustment: -2, stock_before: 7, stock_after: 5, created_at: '2026-11-21T10:00:00' }], pagination: { page: 2, size: 10, total_items: 11, total_pages: 2 } }
      },
      patch: async (path, body, options) => { calls.push({ path, body, options }); return { variant_id: 10, adjustment: -2, warehouse_volume: 5 } },
    },
  })
  const api = exports.useProductApi()
  const result = await api.listStockAdjustments(10, 2, 10)
  assert.deepEqual(plain(calls[0]), { path: '/products/variants/10/stock-adjustments', query: { page: 2, size: 10 } })
  assert.deepEqual(plain(result.list[0]), { id: 1, variantId: 10, operatorId: 6, reason: '盘点', adjustment: -2, stockBefore: 7, stockAfter: 5, createdAt: '2026-11-21T10:00:00' })
  assert.equal(result.pagination.totalItems, 11)
  await api.adjustVariantStock(10, -2, ' 盘点 ', 'adjustment-1')
  assert.deepEqual(plain(calls[1]), {
    path: '/products/variants/10/stock', body: { adjustment: -2, reason: '盘点' },
    options: { headers: { 'Idempotency-Key': 'adjustment-1' } },
  })
  await api.adjustVariantStocks([10], 1, ' 入库 ', 'adjustment-2')
  assert.deepEqual(plain(calls[2]), {
    path: '/products/variants/batch/stock', body: { variant_ids: [10], adjustment: 1, reason: '入库' },
    options: { headers: { 'Idempotency-Key': 'adjustment-2' } },
  })
})

test('stock history ignores old SKU response; adjustment requires reason and refreshes current stock/history', async t => {
  const first = deferred(), second = deferred()
  const firstProduct = deferred()
  let productReads = 0
  let stock = 5
  let adjusted = 0
  const row = () => product({ variants: [variant({ id: 10, warehouseVolume: 5 }), variant({ id: 20, warehouseVolume: stock })] })
  const page = load('pages/products/index.vue', {
    cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    api: {
      listStockAdjustments: id => id === 10 ? first.promise : second.promise,
      getProduct: async () => ++productReads === 1 ? firstProduct.promise : row(),
      adjustVariantStock: async () => { adjusted++; stock += 1; return { warehouseVolume: stock } },
      listProducts: async () => ({ list: [], pagination: { totalItems: 0, totalPages: 0 } }),
    },
    expose: 'openStock, loadStockHistory, selectedVariantId, stockHistory, stockReason, stockAdjustment, submitStock, selectedVariant',
  })
  t.after(page.stop)
  const old = row()
  page.openStock(old)
  page.selectedVariantId.value = 20
  stock = 7
  second.resolve({ list: [{ id: 200 }], pagination: { totalItems: 1 } })
  await page.loadStockHistory()
  await tick()
  first.resolve({ list: [{ id: 100 }], pagination: { totalItems: 1 } })
  firstProduct.resolve(old)
  await tick()
  assert.equal(page.selectedVariant.value.warehouseVolume, 7)
  assert.equal(page.stockHistory.value[0].id, 200)
  await page.submitStock()
  assert.equal(adjusted, 0)
  page.stockReason.value = '盘'.repeat(501)
  await page.submitStock()
  assert.equal(adjusted, 0)
  assert.match(page.messages.at(-1), /1 至 500 个字符/)
  page.stockReason.value = '盘点'
  page.stockAdjustment.value = '1.0'
  await page.submitStock()
  assert.equal(adjusted, 0)
  page.stockAdjustment.value = '1'
  await page.submitStock()
  assert.equal(adjusted, 1)
  assert.equal(page.selectedVariant.value.warehouseVolume, 8)
  assert.equal(page.stockHistory.value[0].id, 200)
})

test('stock history failure still renders authoritative current stock and allows a manual adjustment', async t => {
  let stock = 8
  const row = stock => product({ variants: [variant({ id: 10, warehouseVolume: stock })] })
  const page = load('pages/products/index.vue', {
    api: {
      getProduct: async () => row(stock),
      listStockAdjustments: async () => { throw new Error('history unavailable') },
      adjustVariantStock: async (_id, delta) => { stock += delta; return { warehouseVolume: stock } },
      listProducts: async () => ({ list: [row(stock)], pagination: { totalItems: 1, totalPages: 1 } }),
    },
    cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    expose: 'openStock, loadStockHistory, selectedVariant, stockHistoryError, stockReason, submitStock',
  })
  t.after(page.stop)
  page.openStock(row(10))
  await page.loadStockHistory()
  assert.equal(page.selectedVariant.value.warehouseVolume, 8)
  assert.match(page.stockHistoryError.value, /history unavailable/)
  page.stockReason.value = '盘点'
  await page.submitStock()
  assert.equal(page.selectedVariant.value.warehouseVolume, 9)
})

test('reopening and retrying one unconfirmed adjustment reuses its key and reloads current stock', async t => {
  const calls = []
  const applied = new Map()
  let stock = 10
  const row = () => product({ variants: [variant({ id: 10, warehouseVolume: stock })] })
  const page = load('pages/products/index.vue', {
    cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    api: {
      getProduct: async () => row(),
      listStockAdjustments: async () => ({ list: [], pagination: { totalItems: 0 } }),
      adjustVariantStock: async (id, delta, reason, key) => {
        calls.push({ id, delta, reason, key })
        if (applied.has(key)) return { warehouseVolume: applied.get(key) }
        stock += delta
        applied.set(key, stock)
        if (calls.length === 1) throw new Error('response lost after commit')
        return { warehouseVolume: stock }
      },
      listProducts: async () => ({ list: [row()], pagination: { totalItems: 1, totalPages: 1 } }),
    },
    expose: 'openStock, loadStockHistory, stockOpen, stockAdjustment, stockReason, pendingStockRequest, submitStock, selectedVariant',
  })
  t.after(page.stop)
  page.openStock(row())
  await page.loadStockHistory()
  page.stockAdjustment.value = '5'
  page.stockReason.value = ' Delivery '
  await page.submitStock()
  assert.equal(stock, 15)
  assert.match(page.messages.at(-1), /结果尚未确认/)

  page.stockOpen.value = false
  stock = 13
  page.openStock(row())
  assert.equal(page.stockReason.value, 'Delivery')
  assert.equal(page.stockAdjustment.value, '5')
  await page.submitStock()
  assert.deepEqual(calls[1], calls[0])
  assert.ok(calls[0].key.length >= 16)
  assert.equal(page.selectedVariant.value.warehouseVolume, 13)
  assert.equal(page.pendingStockRequest.value, undefined)

  page.stockReason.value = 'Delivery'
  await page.submitStock()
  assert.notEqual(calls[2].key, calls[0].key)
  assert.equal(stock, 18)
})

test('a pending stock operation survives a new tab and stays scoped to the same admin and product', async t => {
  const storage = new Map()
  const localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key),
  }
  const adminUser = vue.ref({ id: 99, role: 'ADMIN' })
  const calls = []
  const api = {
    getProduct: async () => product(),
    listStockAdjustments: async () => ({ list: [], pagination: { totalItems: 0 } }),
    adjustVariantStock: async (...request) => {
      calls.push(request)
      if (calls.length === 1) throw new Error('response lost after commit')
      return { warehouseVolume: 10 }
    },
    listProducts: async () => ({ list: [product()], pagination: { totalItems: 1, totalPages: 1 } }),
  }
  const options = {
    api, localStorage, cookies: { admin_user_info: adminUser },
    expose: 'openStock, loadStockHistory, stockOpen, stockAdjustment, stockReason, pendingStockRequest, submitStock',
  }
  const original = load('pages/products/index.vue', options)
  original.openStock(product())
  await original.loadStockHistory()
  original.stockAdjustment.value = '5'
  original.stockReason.value = 'Delivery'
  await original.submitStock()
  original.stop()

  adminUser.value = { id: 100, role: 'ADMIN' }
  const reloaded = load('pages/products/index.vue', options)
  t.after(reloaded.stop)
  reloaded.openStock(product())
  assert.equal(reloaded.pendingStockRequest.value, undefined)
  assert.equal(reloaded.stockReason.value, '')

  adminUser.value = { id: 99, role: 'ADMIN' }
  assert.equal(reloaded.stockOpen.value, false)
  reloaded.openStock(product({ id: 8 }))
  assert.equal(reloaded.pendingStockRequest.value, undefined)
  reloaded.openStock(product())
  assert.equal(reloaded.stockReason.value, 'Delivery')
  await reloaded.submitStock()
  assert.deepEqual(calls[1], calls[0])
  assert.equal(storage.size, 0)
})

test('a second tab preserves the in-flight stock request and cannot create a concurrent operation', async t => {
  const sent = deferred()
  const received = deferred()
  const calls = []
  const options = {
    api: {
      getProduct: async () => product(),
      listStockAdjustments: async () => ({ list: [], pagination: { totalItems: 0 } }),
      listStockMovements: async () => ({ list: [], pagination: { totalItems: 0 } }),
      adjustVariantStock: async (...request) => { calls.push(request); sent.resolve(); return received.promise },
      listProducts: async () => ({ list: [product()], pagination: { totalItems: 1, totalPages: 1 } }),
    },
    navigator: lockManager(),
    localStorage: memoryStore(),
    cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    expose: 'openStock, loadStockHistory, stockReason, pendingStockRequest, submitStock',
  }
  const first = load('pages/products/index.vue', options)
  const second = load('pages/products/index.vue', options)
  t.after(first.stop)
  t.after(second.stop)
  first.openStock(product())
  second.openStock(product())
  await Promise.all([first.loadStockHistory(), second.loadStockHistory()])
  first.stockReason.value = '第一次盘点'
  second.stockReason.value = '其他操作'
  const saving = first.submitStock()
  await sent.promise
  await second.submitStock()
  assert.equal(calls.length, 1)
  assert.equal(second.pendingStockRequest.value.key, calls[0][3])
  assert.match(second.messages.at(-1), /核对后重试/)
  received.resolve({ warehouseVolume: 6 })
  await saving
  await second.submitStock()
  assert.equal(calls.length, 1)
  assert.equal(second.pendingStockRequest.value, undefined)
  assert.match(second.messages.at(-1), /已在其他页面处理/)
  second.stockReason.value = '其他操作'
  await second.submitStock()
  assert.equal(calls.length, 2)
  assert.notEqual(calls[1][3], calls[0][3])
  assert.equal(calls[1][2], '其他操作')
})

test('stock adjustment is not sent if its retry key cannot be persisted', async t => {
  let attempts = 0
  const page = load('pages/products/index.vue', {
    api: {
      getProduct: async () => product(),
      listStockAdjustments: async () => ({ list: [], pagination: { totalItems: 0 } }),
      listStockMovements: async () => ({ list: [], pagination: { totalItems: 0 } }),
      adjustVariantStock: async () => { attempts++ },
    },
    localStorage: { ...memoryStore(), setItem() { throw new Error('storage full') } },
    cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    expose: 'openStock, loadStockHistory, stockReason, selectedVariant, submitStock',
  })
  t.after(page.stop)
  page.openStock(product())
  await page.loadStockHistory()
  assert.equal(page.selectedVariant.value.warehouseVolume, 5)
  page.stockReason.value = '盘点'
  await page.submitStock()
  assert.equal(attempts, 0)
  assert.equal(page.stockReason.value, '盘点')
  assert.match(page.messages.at(-1), /无法保存待确认的调整/)
})

test('an authentication rejection in the first stock tab keeps the key while another tab is replaying', async t => {
  for (const statusCode of [401, 403]) {
    const firstSent = deferred()
    const firstResult = deferred()
    const secondSent = deferred()
    const secondResult = deferred()
    const calls = []
    const options = {
      api: {
        getProduct: async () => product(),
        listStockAdjustments: async () => ({ list: [], pagination: { totalItems: 0 } }),
        listStockMovements: async () => ({ list: [], pagination: { totalItems: 0 } }),
        adjustVariantStock: async (...request) => {
          calls.push(request)
          if (calls.length === 1) { firstSent.resolve(); return firstResult.promise }
          secondSent.resolve()
          return secondResult.promise
        },
        listProducts: async () => ({ list: [product()], pagination: { totalItems: 1, totalPages: 1 } }),
      },
      navigator: lockManager(),
      localStorage: memoryStore(),
      cookies: { admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
      expose: 'openStock, loadStockHistory, stockReason, pendingStockRequest, submitStock',
    }
    const first = load('pages/products/index.vue', options)
    const second = load('pages/products/index.vue', options)
    const third = load('pages/products/index.vue', options)
    for (const tab of [first, second, third]) t.after(tab.stop)
    first.openStock(product())
    await first.loadStockHistory()
    first.stockReason.value = '盘点'
    const initial = first.submitStock()
    await firstSent.promise
    second.openStock(product())
    const replay = second.submitStock()
    await secondSent.promise
    firstResult.reject({ statusCode })
    await initial
    third.openStock(product())
    const pendingKey = third.pendingStockRequest.value?.key
    secondResult.resolve({ warehouseVolume: 6 })
    await replay
    assert.equal(pendingKey, calls[0][3], `keep the key through HTTP ${statusCode}`)
    assert.deepEqual(calls[0], calls[1])
    third.openStock(product())
    assert.equal(third.pendingStockRequest.value, undefined)
  }
})

test('stock mutation cannot replay under an access token refreshed for a different administrator', async t => {
  const token = (id, nonce) => `header.${Buffer.from(JSON.stringify({ sub: String(id), typ: 'access', role: 'ADMIN', jti: nonce })).toString('base64url')}.signature`
  const starting = token(99, 'start')
  let refreshed = token(100, 'switched')
  const authToken = vue.ref(starting)
  const stockCalls = []
  const page = load('composables/useHttp.ts', {
    cookies: { admin_auth_token: authToken, admin_user_info: vue.ref({ id: 99, role: 'ADMIN' }) },
    fetch: async (url, options) => {
      if (url === '/auth/refresh') return { status: 200, data: { access_token: refreshed } }
      const bearer = options.headers.get('Authorization')
      stockCalls.push(bearer)
      return bearer === `Bearer ${starting}` ? { status: 401 } : { status: 200, data: 'applied' }
    },
  })
  t.after(page.stop)
  const http = page.exports.useHttp()
  const adjust = () => http.patch('/products/variants/10/stock', { adjustment: 1 }, {
    expectedAdminUserId: 99, headers: { Authorization: `Bearer ${token(100, 'old')}` },
  })
  await assert.rejects(adjust(), { statusCode: 403 })
  assert.deepEqual(stockCalls, [`Bearer ${starting}`])
  assert.equal(authToken.value, starting)
  refreshed = token(99, 'renewed')
  assert.equal(await adjust(), 'applied')
  assert.deepEqual(stockCalls.slice(1), [`Bearer ${starting}`, `Bearer ${refreshed}`])
})

test('removed SKU inventory history loads each source independently and discards late entries', async t => {
  const firstMovement = deferred()
  const movementCalls = []
  const adjustmentCalls = []
  const page = load('pages/products/index.vue', {
    api: {
      listStockAdjustments: async (id, number) => {
        adjustmentCalls.push([id, number])
        if (id === 20) throw new Error('manual history unavailable')
        return { list: [{ id }], pagination: { totalItems: 1 } }
      },
      listStockMovements: async (id, number) => {
        movementCalls.push([id, number])
        if (id === 10) return firstMovement.promise
        return { list: [{ id, orderNo: 'ORDER-20' }], pagination: { totalItems: 15 } }
      },
    },
    expose: 'openStock, archivedVariantId, searchArchivedStockHistory, stockHistoryError, stockMovements, stockMovementPagination, stockPagination, loadOrderStockMovements',
  })
  t.after(page.stop)
  page.openStock(null)
  page.archivedVariantId.value = '10'
  page.searchArchivedStockHistory()
  page.archivedVariantId.value = '20'
  page.searchArchivedStockHistory()
  await tick()
  firstMovement.resolve({ list: [{ id: 10 }], pagination: { totalItems: 1 } })
  await tick()
  assert.match(page.stockHistoryError.value, /manual history unavailable/)
  assert.equal(page.stockMovements.value[0].orderNo, 'ORDER-20')
  assert.equal(page.stockMovementPagination.totalItems, 15)
  page.stockMovementPagination.page = 2
  await page.loadOrderStockMovements()
  assert.deepEqual(movementCalls, [[10, 1], [20, 1], [20, 2]])
  assert.deepEqual(adjustmentCalls, [[10, 1], [20, 1]])
  assert.equal(page.stockPagination.page, 1)
})

test('product form rejects three-decimal material values and accepts exact two-decimal percentages', async t => {
  const form = drawer()
  t.after(form.stop)
  await form.loadDefinitions(form.model.productTypeId)
  form.model.name = 'Fine fabric'
  form.model.variants.push(variant())
  form.model.materials = [{ name: 'Nylon', percentage: '33.333' }, { name: 'Cotton', percentage: '66.667' }]

  assert.match(form.validateDynamicFields(), /小数最多 2 位/)
  form.model.materials[0].percentage = '33.33'
  form.model.materials[1].percentage = '66.67'
  assert.equal(form.validateDynamicFields(), null)
})

test('changed Vue scripts and templates compile locally', () => {
  const compiler = require('vue/compiler-sfc')
  for (const relative of [
    'components/ProductFormDrawer.vue', 'components/ProductVariantEditor.vue',
    'pages/products/index.vue', 'pages/product-metadata/index.vue',
  ]) {
    const source = readFileSync(new URL(relative, root), 'utf8')
    const { descriptor, errors } = compiler.parse(source, { filename: relative })
    assert.deepEqual(errors, [], relative)
    const script = compiler.compileScript(descriptor, { id: relative })
    const template = compiler.compileTemplate({
      id: relative, filename: relative, source: descriptor.template.content,
      compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
    })
    assert.deepEqual(template.errors, [], relative)
  }
})
