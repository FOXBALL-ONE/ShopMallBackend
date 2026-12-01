package top.foxball.shopmall.service.impl

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ReviewStatus
import top.foxball.shopmall.handler.CustomerReviewVersionConflictException
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.repository.CustomerReviewRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.CustomerReviewContentVersion
import top.foxball.shopmall.service.CustomerReviewService
import java.time.LocalDateTime

/**
 * [CustomerReviewService] 的实现：维护评价待审核→审核通过的生命周期，
 * 在内容/状态变化或删除后按商品重算平均分（score），写回受管 Product 实体由脏检查落库。
 */
@Service
@Transactional(readOnly = true)
class CustomerReviewServiceImpl(
    private val customerReviewRepository: CustomerReviewRepository,
    private val productRepository: ProductRepository,
    private val adminAccess: AdminAccessService,
) : CustomerReviewService {
    override fun listPublishedByProduct(productId: Long): List<CustomerReview> =
        pagePublishedByProduct(productId, Pageable.unpaged()).content

    override fun pagePublishedByProduct(productId: Long, pageable: Pageable): Page<CustomerReview> =
        customerReviewRepository.findByProduct_IdAndStatusOrderByCreatedAtDescIdDesc(productId, ReviewStatus.APPROVED, pageable)

    override fun getPublished(id: Long): CustomerReview? =
        customerReviewRepository.findById(id).orElse(null)?.takeIf { it.status == ReviewStatus.APPROVED }

    override fun pageForAdmin(pageable: Pageable): Page<CustomerReview> =
        customerReviewRepository.findAllByOrderByCreatedAtDescIdDesc(pageable)

    override fun getForAdmin(id: Long): CustomerReview? = customerReviewRepository.findById(id).orElse(null)

    @Transactional
    override fun create(customerId: Long, productId: Long, source: CustomerReview): CustomerReview? {
        // Hold the author lock before the product lock, matching account purge.
        adminAccess.requireCustomerForUpdate(customerId)
        val product = productRepository.findByIdForUpdate(productId)
            ?.takeIf { it.status == Product.Status.ACTIVE && it.deletedAt == null }
            ?: return null
        val review = CustomerReview(
            product = product,
            customerId = customerId,
            rating = source.rating,
            title = source.title,
            content = source.content,
            status = ReviewStatus.PENDING,
            verifiedPurchase = false,
        )
        return customerReviewRepository.save(review)
    }

    @Transactional
    override fun updateByCustomer(id: Long, customerId: Long, source: CustomerReview): CustomerReview? {
        adminAccess.requireCustomerForUpdate(customerId)
        val product = lockReviewProduct(id) ?: return null
        val review = customerReviewRepository.findById(id).orElse(null) ?: return null
        if (review.customerId != customerId) {
            throw ForbiddenException("只能修改自己的评价")
        }
        val wasApproved = review.status == ReviewStatus.APPROVED
        review.rating = source.rating
        review.title = source.title
        review.content = source.content
        review.status = ReviewStatus.PENDING
        // 客户修改后评价回到待审核；若原本已通过，平均分随之变化，需重算。
        if (wasApproved) recomputeScore(product)
        return review
    }

    @Transactional
    override fun moderate(
        id: Long,
        contentVersion: String?,
        status: ReviewStatus,
        verifiedPurchase: Boolean?,
        merchantReply: String?,
    ): CustomerReview? {
        val product = lockReviewProduct(id) ?: return null
        val review = customerReviewRepository.findById(id).orElse(null) ?: return null
        if ((status == ReviewStatus.APPROVED || contentVersion != null) &&
            CustomerReviewContentVersion.of(review) != contentVersion
        ) {
            throw CustomerReviewVersionConflictException()
        }
        review.status = status
        verifiedPurchase?.let { review.verifiedPurchase = it }
        merchantReply?.let {
            review.merchantReply = it
            review.merchantRepliedAt = LocalDateTime.now()
        }
        recomputeScore(product)
        return review
    }

    @Transactional
    override fun delete(id: Long, customerId: Long, isAdmin: Boolean): Boolean? {
        val product = lockReviewProduct(id) ?: return null
        val review = customerReviewRepository.findById(id).orElse(null) ?: return null
        if (!isAdmin && review.customerId != customerId) {
            throw ForbiddenException("只能删除自己的评价")
        }
        customerReviewRepository.delete(review)
        if (review.status == ReviewStatus.APPROVED) recomputeScore(product)
        return true
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun deleteAllByCustomers(customerIds: Collection<Long>) {
        if (customerIds.isEmpty()) return
        val productIds = customerReviewRepository.findProductIdsByCustomerIdIn(customerIds)
        if (productIds.isEmpty()) return
        // Include non-approved reviews because a concurrent moderation may publish one before we lock.
        val products = productRepository.findAllByIdForUpdate(productIds)
        customerReviewRepository.deleteAllByCustomerIdIn(customerIds)
        products.forEach(::recomputeScore)
    }

    /** Read only the immutable product ID until its lock is held, then load the current review. */
    private fun lockReviewProduct(reviewId: Long): Product? =
        customerReviewRepository.findProductIdByReviewId(reviewId)?.let(productRepository::findByIdForUpdate)

    private fun recomputeScore(product: Product) {
        product.score = customerReviewRepository.averageRating(requireNotNull(product.id), ReviewStatus.APPROVED)?.toFloat()
    }
}
