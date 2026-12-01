package top.foxball.shopmall.service

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.ReviewStatus

/** 商品评价服务，负责前台展示、客户编辑、后台审核及商品评分同步。 */
interface CustomerReviewService {
    /** 按创建时间倒序返回商品已审核通过的评价。 */
    fun listPublishedByProduct(productId: Long): List<CustomerReview>

    /** 分页读取商品的已审核评价，按创建时间、评价 ID 倒序。 */
    fun pagePublishedByProduct(productId: Long, pageable: Pageable): Page<CustomerReview>

    /** 查询已审核通过的评价；不存在或不可见时返回 `null`。 */
    fun getPublished(id: Long): CustomerReview?

    /** 分页读取后台可管理的评价，包含各审核状态。 */
    fun pageForAdmin(pageable: Pageable): Page<CustomerReview>

    /** 查询后台可见的指定评价；不存在时返回 `null`。 */
    fun getForAdmin(id: Long): CustomerReview?

    /** 为已上架商品创建待审核评价；商品不可用时返回 `null`。 */
    fun create(customerId: Long, productId: Long, source: CustomerReview): CustomerReview?

    /** 客户更新自己的评价，并将其重新置为待审核状态。 */
    fun updateByCustomer(id: Long, customerId: Long, source: CustomerReview): CustomerReview?

    /** 审核评价并按需更新购买认证和商家回复，同时重算商品评分。 */
    fun moderate(
        id: Long,
        contentVersion: String?,
        status: ReviewStatus,
        verifiedPurchase: Boolean?,
        merchantReply: String?,
    ): CustomerReview?

    /** 删除评价；非管理员只能删除自己的评价，目标不存在时返回 `null`。 */
    fun delete(id: Long, customerId: Long, isAdmin: Boolean): Boolean?

    /** 在持有各作者账号锁的清理事务中删除评价并更新受影响的商品评分。 */
    fun deleteAllByCustomers(customerIds: Collection<Long>)
}
