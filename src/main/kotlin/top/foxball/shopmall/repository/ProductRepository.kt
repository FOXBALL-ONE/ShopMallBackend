package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.domain.Specification
import top.foxball.shopmall.entity.jdbc.Product
import java.time.LocalDateTime

/** 商品图片列表中主图的轻量投影，供列表和购物车批量装载。 */
interface ProductPrimaryImage {
    val productId: Long
    val imageUrl: String
}

interface ProductListRow {
    val id: Long
    val version: Long
    val productType: String
    val productTypeId: Long
    val categoryId: Long?
    val name: String
    val status: Product.Status
    val deletedAt: LocalDateTime?
    val videoUrl: String?
    val score: Float?
    val createdAt: LocalDateTime?
    val updatedAt: LocalDateTime?
}

interface ProductImageSummary {
    val productId: Long
    val imageUrl: String
    val altText: String?
    val primary: Boolean
    val sortOrder: Int
}

/** SPU 仓储。SKU 的价格、库存和销量操作必须使用 [ProductVariantRepository]。 */
interface ProductRepository : JpaRepository<Product, Long>, JpaSpecificationExecutor<Product> {
    /** 分页筛选只预取商品的 to-one 关联，商品集合由调用方按用途批量读取。 */
    @EntityGraph(attributePaths = ["productType", "category"])
    override fun findAll(specification: Specification<Product>, pageable: Pageable): Page<Product>

    fun countByStatus(status: Product.Status): Long

    fun countByStatusAndDeletedAtIsNull(status: Product.Status): Long

    fun countByDeletedAtIsNotNull(): Long

    fun findByIdAndStatus(id: Long, status: Product.Status): Product?

    // 集合由服务在同一事务内分批初始化，避免图片、属性与 SKU 之间形成笛卡尔积。
    @EntityGraph(attributePaths = ["productType", "category"])
    fun findDetailedByIdAndStatus(id: Long, status: Product.Status): Product?

    @Query(
        "select p.id as id, p.version as version, pt.code as productType, pt.id as productTypeId, " +
            "c.id as categoryId, p.name as name, p.status as status, p.deletedAt as deletedAt, " +
            "p.videoUrl as videoUrl, p.score as score, p.createdAt as createdAt, p.updatedAt as updatedAt " +
            "from Product p join p.productType pt left join p.category c where p.id in :productIds",
    )
    fun findListRowsByIds(@Param("productIds") productIds: Collection<Long>): List<ProductListRow>

    @Query(
        value = "select product_id as productId, image_url as imageUrl, alt_text as altText, " +
            "is_primary as \"primary\", sort_order as sortOrder from products_images " +
            "where product_id in :productIds order by product_id, sort_order",
        nativeQuery = true,
    )
    fun findImageSummariesByProductIds(@Param("productIds") productIds: Collection<Long>): List<ProductImageSummary>

    @EntityGraph(attributePaths = ["productType", "category", "images", "variants"])
    fun findAllByStatusOrderByCreatedAtDesc(status: Product.Status): List<Product>

    @Query(
        "select distinct p from Product p join p.variants v where p.status = :productStatus and p.deletedAt is null " +
            "and p.images is not empty and v.status = :variantStatus and v.warehouseVolume >= :minimumStock " +
            "and v.price > 0 and (:categoryId is null or p.category.id = :categoryId) " +
            "and (:productType is null or p.productType.code = :productType) " +
            "and (:tagId is null or exists (select t.id from p.tags t where t.id = :tagId and t.active = true)) " +
            "order by p.createdAt desc, p.updatedAt desc, p.id desc",
    )
    @EntityGraph(attributePaths = ["productType", "category"])
    fun findLatestRecommendationCandidates(
        @Param("productStatus") productStatus: Product.Status,
        @Param("variantStatus") variantStatus: top.foxball.shopmall.entity.jdbc.ProductVariant.Status,
        @Param("minimumStock") minimumStock: Int,
        @Param("categoryId") categoryId: Long?,
        @Param("productType") productType: String?,
        @Param("tagId") tagId: Long?,
        pageable: org.springframework.data.domain.Pageable,
    ): List<Product>

    @Query(
        "select distinct p from Product p join p.variants v where p.status = :productStatus and p.deletedAt is null " +
            "and p.images is not empty and p.createdAt >= :createdAfter and v.status = :variantStatus " +
            "and v.warehouseVolume >= :minimumStock and v.price > 0 " +
            "and (:categoryId is null or p.category.id = :categoryId) " +
            "and (:productType is null or p.productType.code = :productType) " +
            "and (:tagId is null or exists (select t.id from p.tags t where t.id = :tagId and t.active = true)) " +
            "order by p.createdAt desc, p.updatedAt desc, p.id desc",
    )
    @EntityGraph(attributePaths = ["productType", "category"])
    fun findNewArrivalRecommendationCandidates(
        @Param("productStatus") productStatus: Product.Status,
        @Param("variantStatus") variantStatus: top.foxball.shopmall.entity.jdbc.ProductVariant.Status,
        @Param("minimumStock") minimumStock: Int,
        @Param("categoryId") categoryId: Long?,
        @Param("productType") productType: String?,
        @Param("tagId") tagId: Long?,
        @Param("createdAfter") createdAfter: java.time.LocalDateTime,
        pageable: org.springframework.data.domain.Pageable,
    ): List<Product>

    @Query(
        "select p from Product p where p.status = :productStatus and p.deletedAt is null " +
            "and p.images is not empty " +
            "and exists (select sv.id from ProductVariant sv where sv.product = p and sv.status = :variantStatus " +
            "and sv.warehouseVolume >= :minimumStock and sv.price > 0) " +
            "and (:categoryId is null or p.category.id = :categoryId) " +
            "and (:productType is null or p.productType.code = :productType) " +
            "and (:tagId is null or exists (select t.id from p.tags t where t.id = :tagId and t.active = true)) " +
            "order by (select coalesce(sum(sv2.salesVolume), 0) from ProductVariant sv2 where sv2.product = p and sv2.status = :variantStatus) desc, " +
            "coalesce(p.score, -1.0) desc, p.createdAt desc, p.id desc",
    )
    @EntityGraph(attributePaths = ["productType", "category"])
    fun findBestSellerRecommendationCandidates(
        @Param("productStatus") productStatus: Product.Status,
        @Param("variantStatus") variantStatus: top.foxball.shopmall.entity.jdbc.ProductVariant.Status,
        @Param("minimumStock") minimumStock: Int,
        @Param("categoryId") categoryId: Long?,
        @Param("productType") productType: String?,
        @Param("tagId") tagId: Long?,
        pageable: org.springframework.data.domain.Pageable,
    ): List<Product>

    @Query(
        "select p from Product p where p.status = :productStatus and p.deletedAt is null " +
            "and p.images is not empty " +
            "and exists (select sv.id from ProductVariant sv where sv.product = p and sv.status = :variantStatus " +
            "and sv.warehouseVolume >= :minimumStock and sv.price > 0) " +
            "and (:categoryId is null or p.category.id = :categoryId) " +
            "and (:productType is null or p.productType.code = :productType) " +
            "and (:tagId is null or exists (select t.id from p.tags t where t.id = :tagId and t.active = true)) " +
            "order by coalesce(p.score, -1.0) desc, " +
            "(select coalesce(sum(sv2.salesVolume), 0) from ProductVariant sv2 where sv2.product = p and sv2.status = :variantStatus) desc, " +
            "p.createdAt desc, p.id desc",
    )
    @EntityGraph(attributePaths = ["productType", "category"])
    fun findHighRatedRecommendationCandidates(
        @Param("productStatus") productStatus: Product.Status,
        @Param("variantStatus") variantStatus: top.foxball.shopmall.entity.jdbc.ProductVariant.Status,
        @Param("minimumStock") minimumStock: Int,
        @Param("categoryId") categoryId: Long?,
        @Param("productType") productType: String?,
        @Param("tagId") tagId: Long?,
        pageable: org.springframework.data.domain.Pageable,
    ): List<Product>

    @EntityGraph(attributePaths = ["productType", "category"])
    fun findRecommendationProductsByIdIn(ids: Collection<Long>): List<Product>

    fun existsByTags_Id(tagId: Long): Boolean

    fun existsByProductType_Id(productTypeId: Long): Boolean

    fun existsByCategory_Id(categoryId: Long): Boolean

    @Query(
        "select (count(p) > 0) from Product p join p.attributes a " +
            "where p.productType.id = :productTypeId and a.code = :code",
    )
    fun existsByProductAttribute(
        @Param("productTypeId") productTypeId: Long,
        @Param("code") code: String,
    ): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Product p where p.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): Product?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Product p where p.id in :productIds order by p.id")
    fun findAllByIdForUpdate(@Param("productIds") productIds: Collection<Long>): List<Product>

    @Query("select p.productType.id from Product p where p.id = :id")
    fun findProductTypeIdById(@Param("id") id: Long): Long?

    @Query(
        value = "select product_id as productId, image_url as imageUrl from products_images " +
            "where product_id in :productIds and is_primary = true",
        nativeQuery = true,
    )
    fun findPrimaryImagesByProductIds(@Param("productIds") productIds: Collection<Long>): List<ProductPrimaryImage>

    @Modifying(flushAutomatically = true)
    @Query("delete from CartItem i where i.variant.product.id in :productIds")
    fun deleteCartItemsForProducts(@Param("productIds") productIds: Collection<Long>): Int

    @Modifying(flushAutomatically = true)
    @Query("delete from CustomerReview r where r.product.id in :productIds")
    fun deleteReviewsForProducts(@Param("productIds") productIds: Collection<Long>): Int
}
