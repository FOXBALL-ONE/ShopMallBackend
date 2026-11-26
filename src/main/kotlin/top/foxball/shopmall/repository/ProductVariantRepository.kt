package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.ProductVariant
import java.math.BigDecimal

interface PublishedVariantSummary {
    val id: Long
    val productId: Long
    val sku: String
    val size: String?
    val color: String
    val price: BigDecimal
    val warehouseVolume: Int
    val salesVolume: Long
    val displayOrder: Int
}

interface ProductVariantListAggregate {
    val productId: Long
    val variantCount: Long
    val activeVariantCount: Long
    val minimumPrice: BigDecimal?
    val totalStock: Long?
    val totalSales: Long?
    val lowStockVariantCount: Long?
}

interface AdminProductVariantListRow {
    val id: Long
    val productId: Long
    val sku: String
    val size: String?
    val color: String
    val price: BigDecimal
    val warehouseVolume: Int
    val salesVolume: Long
    val displayOrder: Int
    val status: ProductVariant.Status
    val optionSignature: String
}

/** SKU 仓储。所有库存及销量变更采用条件更新，避免并发下出现负库存。 */
interface ProductVariantRepository : JpaRepository<ProductVariant, Long> {
    @Query(
        "select v.id as id, v.product.id as productId, v.sku as sku, v.size as size, v.color as color, " +
            "v.price as price, v.warehouseVolume as warehouseVolume, v.salesVolume as salesVolume, " +
            "v.displayOrder as displayOrder from ProductVariant v " +
            "where v.product.id in :productIds and v.status = :status order by v.displayOrder, v.id",
    )
    fun findPublishedSummaries(
        @Param("productIds") productIds: Collection<Long>,
        @Param("status") status: ProductVariant.Status = ProductVariant.Status.ACTIVE,
    ): List<PublishedVariantSummary>

    @Query(
        "select v.product.id as productId, count(v.id) as variantCount, " +
            "sum(case when v.status = :activeStatus then 1 else 0 end) as activeVariantCount, " +
            "min(v.price) as minimumPrice, sum(v.warehouseVolume) as totalStock, " +
            "sum(v.salesVolume) as totalSales, " +
            "sum(case when v.product.status = 'ACTIVE' and v.product.deletedAt is null " +
            "and v.status = :activeStatus and v.warehouseVolume <= :lowStockThreshold then 1 else 0 end) as lowStockVariantCount " +
            "from ProductVariant v where v.product.id in :productIds group by v.product.id",
    )
    fun findListAggregatesByProductIds(
        @Param("productIds") productIds: Collection<Long>,
        @Param("activeStatus") activeStatus: ProductVariant.Status = ProductVariant.Status.ACTIVE,
        @Param("lowStockThreshold") lowStockThreshold: Int,
    ): List<ProductVariantListAggregate>

    @Query(
        "select v.id as id, v.product.id as productId, v.sku as sku, v.size as size, v.color as color, " +
            "v.price as price, v.warehouseVolume as warehouseVolume, v.salesVolume as salesVolume, " +
            "v.displayOrder as displayOrder, v.status as status, v.optionSignature as optionSignature " +
            "from ProductVariant v where v.product.id in :productIds order by v.product.id, v.displayOrder, v.id",
    )
    fun findAdminListRowsByProductIds(@Param("productIds") productIds: Collection<Long>): List<AdminProductVariantListRow>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from ProductVariant v where v.id in :variantIds order by v.id")
    fun findAllByIdForUpdate(@Param("variantIds") variantIds: Collection<Long>): List<ProductVariant>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from ProductVariant v where v.product.id in :productIds order by v.id")
    fun findAllByProductIdsForUpdate(@Param("productIds") productIds: Collection<Long>): List<ProductVariant>

    @EntityGraph(attributePaths = ["product", "product.productType", "product.images", "attributes"])
    fun findDetailedById(id: Long): ProductVariant?

    @Query("select distinct v.product.id from ProductVariant v where v.id in :variantIds order by v.product.id")
    fun findProductIdsByVariantIds(@Param("variantIds") variantIds: Collection<Long>): List<Long>

    fun findBySku(sku: String): ProductVariant?

    @Query("select v.product.id from ProductVariant v where v.id = :id")
    fun findProductIdById(@Param("id") id: Long): Long?

    fun existsBySku(sku: String): Boolean

    fun existsByProduct_IdAndOptionSignature(productId: Long, optionSignature: String): Boolean

    fun existsByProduct_IdAndOptionSignatureAndIdNot(productId: Long, optionSignature: String, id: Long): Boolean

    @Query(
        "select (count(v) > 0) from ProductVariant v join v.attributes a " +
            "where v.product.productType.id = :productTypeId and a.code = :code",
    )
    fun existsByVariantAttribute(
        @Param("productTypeId") productTypeId: Long,
        @Param("code") code: String,
    ): Boolean

    fun findAllByProduct_IdOrderByDisplayOrderAscIdAsc(productId: Long): List<ProductVariant>

    fun countByProduct_IdAndStatus(productId: Long, status: ProductVariant.Status): Long

    fun countByProduct_Id(productId: Long): Long

    @Query(
        "select count(distinct v.product.id) from ProductVariant v where v.product.status = 'ACTIVE' " +
            "and v.product.deletedAt is null and v.status = 'ACTIVE' and v.warehouseVolume <= :threshold",
    )
    fun countListedProductsWithLowStock(@Param("threshold") threshold: Int): Long

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update ProductVariant v set v.warehouseVolume = v.warehouseVolume - :quantity " +
            "where v.id = :variantId and v.status = :active and v.warehouseVolume >= :quantity",
    )
    fun decrementStock(
        @Param("variantId") variantId: Long,
        @Param("quantity") quantity: Int,
        @Param("active") active: ProductVariant.Status = ProductVariant.Status.ACTIVE,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update ProductVariant v set v.warehouseVolume = v.warehouseVolume + :quantity " +
            "where v.id = :variantId and :quantity > 0 and v.warehouseVolume <= :upperBound",
    )
    fun restock(
        @Param("variantId") variantId: Long,
        @Param("quantity") quantity: Int,
        @Param("upperBound") upperBound: Int = Int.MAX_VALUE - quantity,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update ProductVariant v set v.salesVolume = v.salesVolume + :quantity where v.id = :variantId")
    fun incrementSales(@Param("variantId") variantId: Long, @Param("quantity") quantity: Int): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update ProductVariant v set v.salesVolume = v.salesVolume - :quantity " +
            "where v.id = :variantId and v.salesVolume >= :quantity",
    )
    fun decrementSales(@Param("variantId") variantId: Long, @Param("quantity") quantity: Int): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update ProductVariant v set v.warehouseVolume = v.warehouseVolume + :quantity " +
            "where v.id = :variantId and v.warehouseVolume <= :upperBound",
    )
    fun increaseStock(
        @Param("variantId") variantId: Long,
        @Param("quantity") quantity: Int,
        @Param("upperBound") upperBound: Int,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update ProductVariant v set v.warehouseVolume = v.warehouseVolume - :quantity " +
            "where v.id = :variantId and v.warehouseVolume >= :quantity",
    )
    fun decreaseStock(@Param("variantId") variantId: Long, @Param("quantity") quantity: Int): Int
}
