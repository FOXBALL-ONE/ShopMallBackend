import type { CatalogImage, CatalogProduct } from '../data/catalog'

/** Keep the URL and accessible description together, including recommendation API products. */
export function catalogImages(product: Pick<CatalogProduct, 'image_details' | 'images' | 'name'>): CatalogImage[] {
  const images: CatalogImage[] = product.image_details?.length
    ? product.image_details
    : product.images.map(url => ({ url, is_primary: false, alt_text: product.name }))
  return [...images].sort((left, right) =>
    Number(right.is_primary) - Number(left.is_primary)
    || Number(left.sort_order ?? 0) - Number(right.sort_order ?? 0),
  )
}
