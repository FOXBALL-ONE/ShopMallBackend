import type { AttributeDefinition, ProductAttribute } from '~/types/product'

export const MAX_VARIANTS = 200
export const INT_MAX = '2147483647'
export const LONG_MIN = '-9223372036854775808'
export const LONG_MAX = '9223372036854775807'

// Input stays textual; only bounded Int fields are converted at the HTTP boundary.
export function integerInRange(value: string, min: string, max: string): boolean {
  const text = value.trim()
  return /^[+-]?\d+$/.test(text) && BigInt(text) >= BigInt(min) && BigInt(text) <= BigInt(max)
}

export function integerNumber(value: string, min = '0', max = INT_MAX): number {
  if (!integerInRange(value, min, max)) throw new Error(`请输入 ${min} 到 ${max} 之间的整数`)
  return Number(value.trim())
}

export function validPrice(value: string): boolean {
  const text = value.trim()
  return /^\d{1,8}(?:\.\d{1,2})?$/.test(text) && /[1-9]/.test(text)
}

export function fixedPrice(value: string): string {
  if (!validPrice(value)) throw new Error('USD 价格须大于 0，整数最多 8 位、小数最多 2 位')
  const [whole = '0', fraction = ''] = value.trim().split('.')
  return `${BigInt(whole)}.${fraction.padEnd(2, '0')}`
}

export function validMaterialPercentages(values: string[]): boolean {
  const parts = values.map(value => value.trim())
  if (!parts.every(value => /^\d+(?:\.\d+)?$/.test(value) && /[1-9]/.test(value))) return false
  const scale = Math.max(0, ...parts.map(value => value.split('.')[1]?.length ?? 0))
  const total = parts.reduce((sum, value) => {
    const [whole = '0', fraction = ''] = value.split('.')
    return sum + BigInt(whole + fraction.padEnd(scale, '0'))
  }, 0n)
  return total === 100n * 10n ** BigInt(scale)
}

export function attributeHint(definition: AttributeDefinition): string {
  const required = definition.required ? '必填。' : '可选，可清空。'
  switch (definition.valueType) {
    case 'BOOLEAN': return `${required}请选择 true（是）或 false（否）。`
    case 'INTEGER': return `${required}整数范围 ${LONG_MIN} 至 ${LONG_MAX}，不接受小数或科学计数法。`
    case 'DECIMAL': return `${required}使用十进制数字，可带正负号和小数点；不接受科学计数法，按文本保留精度。`
    case 'ENUM': return `${required}只能选择：${definition.allowedValues.join('、')}。`
    default: return `${required}${definition.maxLength == null ? '文本会去除首尾空白。' : `最多 ${definition.maxLength} 个字符，去除首尾空白。`}`
  }
}

export function validateAttribute(definition: AttributeDefinition, value: string): string | null {
  const text = value.trim()
  if (!text) return definition.required ? `${definition.name}：${attributeHint(definition)}` : null
  let valid = true
  switch (definition.valueType) {
    case 'BOOLEAN': valid = text === 'true' || text === 'false'; break
    case 'INTEGER': valid = integerInRange(text, LONG_MIN, LONG_MAX); break
    case 'DECIMAL': valid = /^[+-]?\d+(?:\.\d+)?$/.test(text); break
    case 'ENUM': valid = definition.allowedValues.includes(text); break
    case 'STRING': valid = definition.maxLength == null || text.length <= definition.maxLength; break
  }
  return valid ? null : `${definition.name}：${attributeHint(definition)}`
}

// Disabled/unknown historical values belong to the original aggregate and must
// survive edits verbatim. Only active definitions accept user replacements.
export function mergeAttributes(
  definitions: AttributeDefinition[],
  original: ProductAttribute[],
  current: ProductAttribute[],
): ProductAttribute[] {
  const activeCodes = new Set(definitions.filter(item => item.active).map(item => item.code))
  return [
    ...original.filter(item => !activeCodes.has(item.code)).map(item => ({ ...item })),
    ...current.filter(item => activeCodes.has(item.code) && item.value.trim())
      .map(item => ({ code: item.code, value: item.value.trim() })),
  ]
}

export function createRequestGeneration() {
  let generation = 0
  return {
    next: () => ++generation,
    isCurrent: (value: number) => value === generation,
  }
}

export function metadataFieldsError(input: { name: string; description?: string | null; displayOrder: string }): string | null {
  if (!input.name.trim() || input.name.trim().length > 100) return '名称必填，去除首尾空白后最多 100 个字符'
  if ((input.description?.trim().length ?? 0) > 1000) return '说明最多 1000 个字符'
  if (!integerInRange(input.displayOrder, '0', '1000000')) return '排序须为 0 至 1000000 的整数'
  return null
}
