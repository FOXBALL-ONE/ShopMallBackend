package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Size
import org.springframework.data.domain.PageRequest
import org.springframework.http.ResponseEntity
import top.foxball.shopmall.handler.ParamErrorException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.entity.jdbc.ReviewStatus
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.CustomerReviewContentVersion
import top.foxball.shopmall.service.CustomerReviewService
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDateTime

/**
 * @folder 商品/评价
 */
@RestController
@RequestMapping("/admin/api/customer-reviews")
class AdminCustomerReviewController(
    private val customerReviewService: CustomerReviewService,
    private val adminAccessService: AdminAccessService,
    private val userService: UserService,
    private val builder: ResponseBuilder,
) {

    /**
     * @api 获取管理端评价列表
     * @param page 页码，从 1 开始
     * @param size 每页条数，最多 100 条
     */
    @GetMapping
    fun getAdminReviews(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("page", defaultValue = "1") @Min(1) page: Int,
        @RequestParam("size", defaultValue = "24") @Min(1) @Max(100) size: Int,
    ): ResponseEntity<Response> {
        data class ReviewData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            @param:JsonProperty("customer_username")
            val customerUsername: String,
            val rating: Int,
            val title: String?,
            val content: String,
            @param:JsonProperty("content_version")
            val contentVersion: String,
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

        adminAccessService.requireAdmin(adminId)
        if ((page - 1L) * size > Int.MAX_VALUE) {
            throw ParamErrorException("当前 size 下 page 不得超过 ${Int.MAX_VALUE / size + 1L}")
        }
        val reviews = customerReviewService.pageForAdmin(PageRequest.of(page - 1, size))
        val records = reviews.content
        val usernamesById = userService.getUsernamesByIds(records.map { it.customerId }.distinct())
        val list = records.map {
            ReviewData(
                id = requireNotNull(it.id),
                productId = requireNotNull(it.product?.id),
                customerId = it.customerId,
                customerUsername = usernamesById[it.customerId] ?: "已删除用户",
                rating = it.rating,
                title = it.title,
                content = it.content,
                contentVersion = CustomerReviewContentVersion.of(it),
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
     * @api 获取管理端评价
     * @param id 评价 ID
     */
    @GetMapping("/{id}")
    fun getAdminReview(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("id") id: Long,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            @param:JsonProperty("customer_username")
            val customerUsername: String,
            val rating: Int,
            val title: String?,
            val content: String,
            @param:JsonProperty("content_version")
            val contentVersion: String,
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

        adminAccessService.requireAdmin(adminId)
        val review = customerReviewService.getForAdmin(id) ?: return builder.notFound().build()
        val customerUsername = userService.getUsernameById(review.customerId) ?: "已删除用户"
        val rs = Response(
            id = requireNotNull(review.id),
            productId = requireNotNull(review.product?.id),
            customerId = review.customerId,
            customerUsername = customerUsername,
            rating = review.rating,
            title = review.title,
            content = review.content,
            contentVersion = CustomerReviewContentVersion.of(review),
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
     * @api 审核评价
     * @param id 评价 ID
     * @param contentVersion 从后台列表或详情读取的内容版本，批准时必填
     * @param status 审核状态
     * @param verifiedPurchase 是否已验证购买
     * @param merchantReply 商家回复
     */
    @PutMapping("/{id}/moderation")
    fun moderateReview(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("id") id: Long,
        @RequestParam("content_version", required = false) @Size(min = 64, max = 64) contentVersion: String?,
        @RequestParam("status") status: ReviewStatus,
        @RequestParam("verified_purchase", required = false) verifiedPurchase: Boolean?,
        @RequestParam("merchant_reply", required = false) @Size(max = 1000) merchantReply: String?,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            @param:JsonProperty("customer_username")
            val customerUsername: String,
            @param:JsonProperty("content_version")
            val contentVersion: String,
            @param:JsonProperty("verified_purchase")
            val verifiedPurchase: Boolean,
            val status: String,
            @param:JsonProperty("merchant_reply")
            val merchantReply: String?,
            @param:JsonProperty("merchant_replied_at")
            val merchantRepliedAt: LocalDateTime?,
            @param:JsonProperty("updated_at")
            val updatedAt: LocalDateTime?,
        )

        adminAccessService.requireAdmin(adminId)
        val review = customerReviewService.moderate(id, contentVersion, status, verifiedPurchase, merchantReply)
            ?: return builder.notFound().build()
        val customerUsername = userService.getUsernameById(review.customerId) ?: "已删除用户"
        val rs = Response(
            id = requireNotNull(review.id),
            customerId = review.customerId,
            customerUsername = customerUsername,
            contentVersion = CustomerReviewContentVersion.of(review),
            verifiedPurchase = review.verifiedPurchase,
            status = review.status.name,
            merchantReply = review.merchantReply,
            merchantRepliedAt = review.merchantRepliedAt,
            updatedAt = review.updatedAt,
        )
        return builder.ok().data(rs).build()
    }
}
