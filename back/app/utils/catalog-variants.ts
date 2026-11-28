import type { CatalogVariant } from '../data/catalog'
import type { CatalogAttributeDefinition } from '../composables/useCatalogApi'

// JSON encodes values so an actual string such as "null" cannot collide with absence.
export const MISSING_OPTION = 'null'
export const SKU_DIMENSION = '@sku'
export type VariantDimension = { code: string; name?: string; kind?: 'size' | 'color'; values: string[] }
export type OptionAvailability = { available: boolean; soldOut: boolean }
export type VariantIndex = {
  variants: Map<number, CatalogVariant>
  dimensions: VariantDimension[]
  options: Map<string, Map<string, Set<number>>>
  all: Set<number>
  inStock: Set<number>
}

export function optionText(token: string): string | null {
  return JSON.parse(token) as string | null
}

export function buildVariantIndex(
  source: CatalogVariant[],
  definitions: Pick<CatalogAttributeDefinition, 'code' | 'name' | 'scope' | 'display_order'>[] = [],
): VariantIndex {
  const variants = new Map([...source]
    .sort((a, b) => a.display_order - b.display_order || a.id - b.id)
    .map(variant => [variant.id, variant]))
  // Attribute codes are snake_case, so reserved internal keys cannot collide with
  // valid historical attributes named size or color. Keep legacy base keys otherwise.
  const attributeCodes = new Set([...variants.values()].flatMap(variant => variant.attributes.map(attribute => attribute.code)))
  const sizeCode = attributeCodes.has('size') ? '@size' : 'size'
  const colorCode = attributeCodes.has('color') ? '@color' : 'color'
  const values = new Map([...variants].map(([id, variant]) => {
    const attributes = new Map(variant.attributes.map(attribute => [attribute.code, attribute.value]))
    attributes.set(sizeCode, variant.size ?? '')
    attributes.set(colorCode, variant.color ?? '')
    return [id, attributes] as const
  }))
  const dimensions = new Map<string, VariantDimension>()
  if ([...values.values()].some(value => value.get(sizeCode))) {
    dimensions.set(sizeCode, { code: sizeCode, kind: 'size', values: [] })
  }
  for (const definition of [...definitions].filter(item => item.scope === 'VARIANT').sort((a, b) => a.display_order - b.display_order)) {
    dimensions.set(definition.code, { ...dimensions.get(definition.code), code: definition.code, name: definition.name, values: [] })
  }
  for (const variant of variants.values()) {
    for (const attribute of variant.attributes) {
      if (!dimensions.has(attribute.code)) dimensions.set(attribute.code, { code: attribute.code, values: [] })
    }
  }
  if ([...values.values()].some(value => value.get(colorCode))) {
    dimensions.set(colorCode, { code: colorCode, kind: 'color', values: [] })
  }
  // The combined size is redundant only when every SKU actually has both parts.
  if (variants.size > 0 && [...values.values()].every(value =>
    value.get('top_size') && value.get('bottom_size')
    && value.get(sizeCode) === `${value.get('top_size')}/${value.get('bottom_size')}`,
  )) dimensions.delete(sizeCode)

  const signatures = new Set<string>()
  let duplicateCombination = false
  for (const value of values.values()) {
    const signature = JSON.stringify([...dimensions.keys()].map(code => value.get(code) || null))
    if (signatures.has(signature)) duplicateCombination = true
    signatures.add(signature)
  }
  // Historical duplicate combinations must never silently pick the first SKU.
  if (duplicateCombination) {
    dimensions.set(SKU_DIMENSION, { code: SKU_DIMENSION, values: [] })
    for (const [id, value] of values) value.set(SKU_DIMENSION, `${variants.get(id)!.sku} (#${id})`)
  }

  const options = new Map<string, Map<string, Set<number>>>()
  for (const dimension of dimensions.values()) {
    const buckets = new Map<string, Set<number>>()
    for (const [id, value] of values) {
      const token = JSON.stringify(value.get(dimension.code) || null)
      if (!buckets.has(token)) buckets.set(token, new Set())
      buckets.get(token)!.add(id)
    }
    dimension.values = [...buckets.keys()]
    options.set(dimension.code, buckets)
  }
  return {
    variants, dimensions: [...dimensions.values()], options,
    all: new Set(variants.keys()),
    inStock: new Set([...variants].filter(([, variant]) => variant.warehouse_volume > 0).map(([id]) => id)),
  }
}

function matchingIds(index: VariantIndex, selection: Record<string, string>, excluding?: string): Set<number> {
  const buckets = Object.entries(selection)
    .filter(([code]) => code !== excluding)
    .map(([code, value]) => index.options.get(code)?.get(value) ?? new Set<number>())
    .sort((a, b) => a.size - b.size)
  if (!buckets.length) return index.all
  return new Set([...buckets[0]!].filter(id => buckets.every(bucket => bucket.has(id))))
}

export function evaluateVariantSelection(index: VariantIndex, selection: Record<string, string>) {
  const matched = matchingIds(index, selection)
  const availability = new Map<string, Map<string, OptionAvailability>>()
  for (const dimension of index.dimensions) {
    const compatible = matchingIds(index, selection, dimension.code)
    const options = new Map<string, OptionAvailability>()
    // Each SKU occurs once per dimension, rather than scanning all SKUs for every option.
    for (const [value, ids] of index.options.get(dimension.code)!) {
      let exists = false
      let available = false
      for (const id of ids) {
        if (!compatible.has(id)) continue
        exists = true
        if (index.inStock.has(id)) { available = true; break }
      }
      options.set(value, { available, soldOut: exists && !available })
    }
    availability.set(dimension.code, options)
  }
  const matches = [...matched].map(id => index.variants.get(id)!)
  return {
    matches,
    selectedVariant: index.dimensions.every(dimension => Object.hasOwn(selection, dimension.code)) && matches.length === 1
      ? matches[0]! : null,
    availability,
  }
}
