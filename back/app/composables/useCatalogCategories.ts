import type { CatalogCategory } from '~/data/catalog'

export function useCatalogCategories() {
  const catalogApi = useCatalogApi()

  return useAsyncData<CatalogCategory[]>(
    'catalog-categories',
    async () => (await catalogApi.listCategories()).filter(category => category.status === 'ACTIVE'),
    { default: () => [] }
  )
}
