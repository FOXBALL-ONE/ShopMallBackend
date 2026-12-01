import { onMounted, onScopeDispose, ref, watch, type Ref } from 'vue'

interface PublicReview {
  id: number
  product_id: number
  rating: number
  title: string | null
  content: string
  verified_purchase: boolean
  merchant_reply: string | null
  created_at: string | null
}

interface ReviewPage {
  list: PublicReview[]
  pagination: {
    page: number
    total_pages: number
  }
}

const reviewPageSize = 24

export function useProductReviews(productId: Readonly<Ref<number | undefined>>) {
  const http = useHttp()
  const reviews = ref<PublicReview[]>([])
  const reviewsStatus = ref<'idle' | 'pending' | 'success' | 'error'>('idle')
  const reviewPage = ref(1)
  const reviewPageCount = ref(1)
  let request: AbortController | undefined
  let mounted = false

  async function refreshReviews() {
    request?.abort()
    const id = productId.value
    reviews.value = []
    if (id === undefined) {
      reviewsStatus.value = 'idle'
      return
    }
    request = new AbortController()
    const { signal } = request
    reviewsStatus.value = 'pending'
    try {
      while (!signal.aborted) {
        const page = reviewPage.value
        const result = await http.get<ReviewPage>(
          `/products/${id}/reviews`, { page, size: reviewPageSize }, { signal, retry: 0 }
        )
        if (signal.aborted) return
        const { page: responsePage, total_pages: totalPages } = result.pagination
        if (responsePage !== page || !Number.isSafeInteger(totalPages) || totalPages < 0
          || result.list.some(review => review.product_id !== id)) {
          throw new Error('Unexpected product reviews page')
        }
        reviewPageCount.value = Math.max(1, totalPages)
        if (page > reviewPageCount.value) {
          reviewPage.value = reviewPageCount.value
          continue
        }
        reviews.value = result.list
        reviewsStatus.value = 'success'
        return
      }
    } catch {
      if (!signal.aborted) reviewsStatus.value = 'error'
    }
  }

  function changeReviewPage(page: number) {
    if (!Number.isInteger(page) || page < 1 || page > reviewPageCount.value || page === reviewPage.value) return
    reviewPage.value = page
    return refreshReviews()
  }

  watch(productId, () => {
    reviewPage.value = 1
    reviewPageCount.value = 1
    if (mounted) void refreshReviews()
  }, { flush: 'sync' })
  onMounted(() => {
    mounted = true
    void refreshReviews()
  })
  onScopeDispose(() => request?.abort())

  return { reviews, reviewsStatus, reviewPage, reviewPageCount, changeReviewPage, refreshReviews }
}
