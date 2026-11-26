package top.foxball.shopmall.service

import org.springframework.data.domain.Page
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ProductStockAdjustment
import java.math.BigDecimal
import java.time.LocalDateTime

data class AdminProductListSummary(
    val id: Long,
    val version: Long,
    val productType: String,
    val productTypeId: Long,
    val categoryId: Long?,
    val name: String,
    val status: Product.Status,
    val deletedAt: LocalDateTime?,
    val images: List<ProductImage>,
    val videoUrl: String?,
    val score: Float?,
    val variantCount: Long,
    val activeVariantCount: Long,
    val minimumPrice: BigDecimal?,
    val totalStock: Long,
    val totalSales: Long,
    val lowStockVariantCount: Long,
    val variants: List<AdminProductVariantSummary>,
    val createdAt: LocalDateTime?,
    val updatedAt: LocalDateTime?,
)

data class AdminProductVariantSummary(
    val id: Long,
    val sku: String,
    val size: String?,
    val color: String,
    val price: BigDecimal,
    val warehouseVolume: Int,
    val salesVolume: Long,
    val displayOrder: Int,
    val status: ProductVariant.Status,
    val optionSignature: String,
)

/** 管理端统一 Product 查询及生命周期操作。SKU 库存通过 variantId 调整。 */
interface AdminProductService {
    enum class SortBy { CREATED_AT, UPDATED_AT, NAME, PRICE, STOCK, SALES }

    fun list(
        productType: String?,
        status: Product.Status?,
        deleted: Boolean?,
        keyword: String?,
        lowStock: Boolean,
        lowStockThreshold: Int,
        sortBy: SortBy,
        ascending: Boolean,
        page: Int,
        size: Int,
    ): Page<AdminProductListSummary>

    fun updateStatus(id: Long, status: Product.Status): Product.Status?
    fun updateStatuses(ids: Collection<Long>, status: Product.Status): Int
    fun softDelete(ids: Collection<Long>): Int
    fun permanentlyDelete(ids: Collection<Long>): Int
    fun restore(id: Long): Product.Status?
    fun restore(ids: Collection<Long>): Int
    fun adjustStock(variantId: Long, adjustment: Int, reason: String, operatorId: Long, operationKey: String): Int?
    fun adjustStocks(
        variantIds: Collection<Long>,
        adjustment: Int,
        reason: String,
        operatorId: Long,
        operationKey: String,
    ): Map<Long, Int>
    fun listStockAdjustments(variantId: Long, page: Int, size: Int): Page<ProductStockAdjustment>
    fun listOrderStockMovements(variantId: Long, page: Int, size: Int): Page<OrderStockMovement>
}
