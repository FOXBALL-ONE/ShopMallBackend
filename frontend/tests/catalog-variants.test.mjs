import assert from 'node:assert/strict'
import test from 'node:test'
import { buildVariantIndex, evaluateVariantSelection, MISSING_OPTION, optionText, SKU_DIMENSION } from '../app/utils/catalog-variants.ts'

const variant = (id, attributes = [], extra = {}) => ({
  id, sku: `SKU-${id}`, color: 'black', size: null, price: '12.00', currency: 'USD',
  warehouse_volume: 5, sales_volume: 0, display_order: 0, attributes, ...extra,
})

test('historical custom size and color remain distinct from base fields without showing internal keys', () => {
  const index = buildVariantIndex([
    variant(1, [{ code: 'size', value: 'SHORT' }, { code: 'color', value: 'WARM' }], { size: 'M' }),
    variant(2, [{ code: 'size', value: 'LONG' }, { code: 'color', value: 'COOL' }], { size: 'M' }),
  ], [{ code: 'size', name: 'Fit', scope: 'VARIANT', display_order: 0 }, { code: 'color', name: 'Undertone', scope: 'VARIANT', display_order: 1 }])
  assert.equal(index.dimensions.some(dimension => dimension.code === SKU_DIMENSION), false)
  assert.equal(index.dimensions.find(dimension => dimension.code === 'size').name, 'Fit')
  assert.equal(index.dimensions.find(dimension => dimension.kind === 'size').code, '@size')
  const selection = { '@size': '"M"', '@color': '"black"', size: '"LONG"', color: '"COOL"' }
  assert.equal(evaluateVariantSelection(index, selection).selectedVariant.id, 2)
})

test('定义失败时从实际 SKU 建维度，缺值有可选且不碰撞的 token', () => {
  const index = buildVariantIndex([
    variant(1, [{ code: 'cup', value: 'A' }]),
    variant(2),
    variant(3, [{ code: 'cup', value: 'null' }]),
  ])
  assert.deepEqual(index.dimensions.find(item => item.code === 'cup').values.map(optionText), ['A', null, 'null'])
  assert.equal(evaluateVariantSelection(index, { cup: MISSING_OPTION, color: '"black"' }).selectedVariant.id, 2)
  assert.equal(evaluateVariantSelection(index, { cup: '"null"', color: '"black"' }).selectedVariant.id, 3)
  assert.equal(evaluateVariantSelection(index, { color: '"black"' }).selectedVariant, null)
})

test('停用的历史规格仍能区分 SKU，保留标签与排序', () => {
  const index = buildVariantIndex([variant(1, [{ code: 'legacy', value: 'A' }]), variant(2)], [
    { code: 'legacy', name: 'Legacy cup', scope: 'VARIANT', display_order: 2, active: false },
  ])
  assert.equal(index.dimensions[0].name, 'Legacy cup')
  assert.equal(evaluateVariantSelection(index, { legacy: MISSING_OPTION, color: '"black"' }).selectedVariant.id, 2)
})

test('相同规格的不同 SKU 必须明确选出唯一 SKU', () => {
  const index = buildVariantIndex([variant(1), variant(2)])
  assert.ok(index.dimensions.some(dimension => dimension.code === SKU_DIMENSION))
  assert.equal(evaluateVariantSelection(index, { color: '"black"' }).selectedVariant, null)
  const token = index.dimensions.find(dimension => dimension.code === SKU_DIMENSION).values[1]
  assert.equal(evaluateVariantSelection(index, { color: '"black"', [SKU_DIMENSION]: token }).selectedVariant.id, 2)
})

test('索引区分售罄与不存在的组合，并支持清除一个维度后切换', () => {
  const index = buildVariantIndex([
    variant(1, [], { size: 'S' }),
    variant(2, [], { size: 'M', warehouse_volume: 0 }),
    variant(3, [], { size: 'M', color: 'white' }),
  ])
  const result = evaluateVariantSelection(index, { size: '"S"', color: '"black"' })
  assert.deepEqual(result.availability.get('size').get('"M"'), { available: false, soldOut: true })
  assert.deepEqual(result.availability.get('color').get('"white"'), { available: false, soldOut: false })
  assert.equal(evaluateVariantSelection(index, {}).availability.get('color').get('"white"').available, true)
})

test('组合尺码仅在所有 SKU 都可由实际上下尺码推导时隐藏', () => {
  const attributes = [{ code: 'top_size', value: 'S' }, { code: 'bottom_size', value: 'M' }]
  assert.equal(buildVariantIndex([variant(1, attributes, { size: 'S/M' })]).dimensions.some(item => item.code === 'size'), false)
  assert.equal(buildVariantIndex([variant(1, attributes, { size: 'S/M' }), variant(2, [], { size: 'L' })]).dimensions.some(item => item.code === 'size'), true)
})

test('200 SKU 的每个实际组合均可唯一选择，评估不再读取原始属性', () => {
  const items = Array.from({ length: 200 }, (_, i) => variant(i + 1, [{ code: 'cup', value: `C${i}` }]))
  const index = buildVariantIndex(items)
  for (const item of items) Object.defineProperty(item, 'attributes', { get() { throw new Error('重复扫描原始 SKU 属性') } })
  for (let i = 0; i < 200; i++) {
    const result = evaluateVariantSelection(index, { cup: JSON.stringify(`C${i}`), color: '"black"' })
    assert.equal(result.selectedVariant.id, i + 1)
  }
})
