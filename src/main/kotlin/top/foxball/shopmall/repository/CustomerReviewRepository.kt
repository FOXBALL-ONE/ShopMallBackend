package top.foxball.shopmall.repository

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.ReviewStatus

interface CustomerReviewRepository : JpaRepository<CustomerReview, Long> {
    fun findByProduct_IdAndStatusOrderByCreatedAtDescIdDesc(
        productId: Long,
        status: ReviewStatus,
        pageable: Pageable,
    ): Page<CustomerReview>

    fun findAllByOrderByCreatedAtDescIdDesc(pageable: Pageable): Page<CustomerReview>

    @Query("select r.product.id from CustomerReview r where r.id = :reviewId")
    fun findProductIdByReviewId(@Param("reviewId") reviewId: Long): Long?

    @Query("select distinct r.product.id from CustomerReview r where r.customerId in :customerIds")
    fun findProductIdsByCustomerIdIn(@Param("customerIds") customerIds: Collection<Long>): List<Long>

    @Query("select avg(r.rating) from CustomerReview r where r.product.id = :productId and r.status = :status")
    fun averageRating(@Param("productId") productId: Long, @Param("status") status: ReviewStatus): Double?

    @Modifying(flushAutomatically = true)
    @Query("delete from CustomerReview r where r.customerId in :customerIds")
    fun deleteAllByCustomerIdIn(@Param("customerIds") customerIds: Collection<Long>): Int
}
