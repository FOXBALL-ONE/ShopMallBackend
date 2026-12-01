package top.foxball.shopmall.controller

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import top.foxball.shopmall.handler.ParamErrorException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.ReviewStatus
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.CustomerReviewService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDateTime

/**
 * @folder 商品/评价
 */
@RestController
class CustomerReviewController(
    private val customerReviewService: CustomerReviewService,
    private val adminAccessService: AdminAccessService,
    private val builder: ResponseBuilder,
) {
    /**
     * @api 获取商品公开评价列表
     * @param productId 商品 ID
     * @param page 页码，从 1 开始
     * @param size 每页条数，最多 100 条
     */
    @GetMapping("/api/products/{product_id}/reviews")
    fun getPublishedReviews(
        @PathVariable("product_id") productId: Long,
        @RequestParam("page", defaultValue = "1") @Min(1) page: Int,
        @RequestParam("size", defaultValue = "24") @Min(1) @Max(100) size: Int,
    ): ResponseEntity<Response> {
        data class ReviewData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            val rating: Int,
            val title: String?,
            val content: String,
            @param:JsonProperty("verified_purchase")
            val verifiedPurchase: Boolean,
            val status: String,
            @param:JsonProperty("merchant_reply")
            val merchantReply: String?,
            @param:JsonProperty("merchant_replied_at")
            val merchantRepliedAt: LocalDateTime?,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
            @param:JsonProperty("updated_at")
            val updatedAt: LocalDateTime?,
        )

        data class Pagination(
            val page: Int,
            val size: Int,
            @param:JsonProperty("total_items")
            val totalItems: Long,
            @param:JsonProperty("total_pages")
            val totalPages: Int,
        )

        data class Response(val list: List<ReviewData>, val pagination: Pagination)

        if ((page - 1L) * size > Int.MAX_VALUE) {
            throw ParamErrorException("当前 size 下 page 不得超过 ${Int.MAX_VALUE / size + 1L}")
        }
        val reviews = customerReviewService.pagePublishedByProduct(productId, PageRequest.of(page - 1, size))
        val list = reviews.content.map {
            ReviewData(
                id = requireNotNull(it.id),
                productId = requireNotNull(it.product?.id),
                rating = it.rating,
                title = it.title,
                content = it.content,
                verifiedPurchase = it.verifiedPurchase,
                status = it.status.name,
                merchantReply = it.merchantReply,
                merchantRepliedAt = it.merchantRepliedAt,
                createdAt = it.createdAt,
                updatedAt = it.updatedAt,
            )
        }
        val rs = Response(list, Pagination(page, size, reviews.totalElements, reviews.totalPages))
        return builder.ok().data(rs).build()
    }

    /**
     * @api 获取公开评价
     * @param id 评价 ID
     */
    @GetMapping("/api/customer-reviews/{id}")
    fun getPublishedReview(
        @PathVariable("id") id: Long,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            val rating: Int,
            val title: String?,
            val content: String,
            @param:JsonProperty("verified_purchase")
            val verifiedPurchase: Boolean,
            val status: String,
            @param:JsonProperty("merchant_reply")
            val merchantReply: String?,
            @param:JsonProperty("merchant_replied_at")
            val merchantRepliedAt: LocalDateTime?,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
            @param:JsonProperty("updated_at")
            val updatedAt: LocalDateTime?,
        )

        val review = customerReviewService.getPublished(id) ?: return builder.notFound().build()
        val rs = Response(
            id = requireNotNull(review.id),
            productId = requireNotNull(review.product?.id),
            rating = review.rating,
            title = review.title,
            content = review.content,
            verifiedPurchase = review.verifiedPurchase,
            status = review.status.name,
            merchantReply = review.merchantReply,
            merchantRepliedAt = review.merchantRepliedAt,
            createdAt = review.createdAt,
            updatedAt = review.updatedAt,
        )
        return builder.ok().data(rs).build()
    }

    /**
     * @api 创建商品评价
     * @param productId 商品 ID
     * @param rating 评分
     * @param title 评价标题
     * @param content 评价内容
     */
    @PostMapping("/api/products/{productId}/reviews")
    fun createReview(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("productId") productId: Long,
        @RequestParam("rating") @Min(1) @Max(5) rating: Int,
        @RequestParam("title", required = false) @Size(max = 100) title: String?,
        @RequestParam("content") @NotBlank @Size(max = 2000) content: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            val rating: Int,
            val title: String?,
            val content: String,
            val status: String,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
        )

        adminAccessService.requireCustomer(userId)
        val review = customerReviewService.create(
            userId,
            productId,
            CustomerReview(rating = rating, title = title, content = content),
        ) ?: return builder.notFound().build()
        val rs = Response(
            id = requireNotNull(review.id),
            productId = requireNotNull(review.product?.id),
            rating = review.rating,
            title = review.title,
            content = review.content,
            status = review.status.name,
            createdAt = review.createdAt,
        )
        return builder.status(HttpStatus.CREATED).data(rs).build()
    }

    /**
     * @api 更新自己的评价
     * @param id 评价 ID
     * @param rating 评分
     * @param title 评价标题
     * @param content 评价内容
     */
    @PutMapping("/api/customer-reviews/{id}")
    fun updateReview(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("id") id: Long,
        @RequestParam("rating") @Min(1) @Max(5) rating: Int,
        @RequestParam("title", required = false) @Size(max = 100) title: String?,
        @RequestParam("content") @NotBlank @Size(max = 2000) content: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            val rating: Int,
            val title: String?,
            val content: String,
            val status: String,
            @param:JsonProperty("updated_at")
            val updatedAt: LocalDateTime?,
        )

        adminAccessService.requireCustomer(userId)
        val review = customerReviewService.updateByCustomer(
            id,
            userId,
            CustomerReview(rating = rating, title = title, content = content),
        ) ?: return builder.notFound().build()
        val rs = Response(
            id = requireNotNull(review.id),
            productId = requireNotNull(review.product?.id),
            rating = review.rating,
            title = review.title,
            content = review.content,
            status = review.status.name,
            updatedAt = review.updatedAt,
        )
        return builder.ok().data(rs).build()
    }

    /**
     * @api 删除评价
     * @param id 评价 ID
     */
    @DeleteMapping("/api/customer-reviews/{id}")
    fun deleteReview(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("id") id: Long,
    ): ResponseEntity<Response> {
        data class Response(val id: Long, val deleted: Boolean)

        val deleted = customerReviewService.delete(id, userId, adminAccessService.isAdmin(userId))
            ?: return builder.notFound().build()
        val rs = Response(id, deleted)
        return builder.ok().data(rs).build()
    }

}
