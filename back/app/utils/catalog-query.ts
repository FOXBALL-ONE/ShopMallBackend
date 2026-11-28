import type { CatalogProductQuery } from '../data/catalog'

export function catalogPageNumber(value: unknown): number {
  const page = Number(value)
  return Number.isSafeInteger(page) && page > 0 ? page : 1
}

export function catalogSortName(value: unknown): string {
  return ['newest', 'best-selling', 'price-low', 'price-high'].includes(String(value)) ? String(value) : 'newest'
}

export function catalogSort(value: unknown): Pick<CatalogProductQuery, 'sort_by' | 'ascending'> {
  switch (catalogSortName(value)) {
    case 'price-low': return { sort_by: 'PRICE', ascending: true }
    case 'price-high': return { sort_by: 'PRICE', ascending: false }
    case 'best-selling': return { sort_by: 'SALES', ascending: false }
    default: return { sort_by: 'CREATED_AT', ascending: false }
  }
}
