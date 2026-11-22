package top.foxball.shopmall.service

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.data.domain.Page
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.repository.PublishedVariantSummary
import java.math.BigDecimal
import java.time.LocalDateTime

data class ProductAttributeInput(val code: String, val value: String)
data class ProductImageInput(
    val url: String,
    @param:JsonProperty("alt_text") val altText: String?,
    val primary: Boolean,
)
data class ProductMaterialInput(val name: String, val percentage: BigDecimal)
data class ProductVariantInput(
    val sku: String,
    val size: String?,
    val color: String,
    val price: BigDecimal,
    @param:JsonProperty("warehouse_volume") val warehouseVolume: Int,
    val status: ProductVariant.Status,
    @param:JsonProperty("display_order") val displayOrder: Int,
    val attributes: List<ProductAttributeInput>,
    val id: Long? = null,
)

data class CreateProductCommand(
    val productTypeId: Long,
    val categoryId: Long?,
    val name: String,
    val status: Product.Status,
    val highlights: List<String>,
    val materials: List<ProductMaterialInput>,
    val attributes: List<ProductAttributeInput>,
    val images: List<ProductImageInput>,
    val videoUrl: String? = null,
    val fitSense: String?,
    val description: String?,
    val designAndExtras: List<String>,
    val careInstructions: List<String>,
    val tagIds: Set<Long>,
    val variants: List<ProductVariantInput>,
)

data class UpdateProductCommand(
    val version: Long,
    val categoryId: Long?,
    val name: String,
    val status: Product.Status,
    val highlights: List<String>,
    val materials: List<ProductMaterialInput>,
    val attributes: List<ProductAttributeInput>,
    val images: List<ProductImageInput>,
    val videoUrl: String? = null,
    val fitSense: String?,
    val description: String?,
    val designAndExtras: List<String>,
    val careInstructions: List<String>,
    val tagIds: Set<Long>,
    val variants: List<ProductVariantInput>,
)

/** 列表快照不初始化商品详情集合、SKU 属性或停用 SKU。 */
data class PublishedProductSummary(
    val id: Long,
    val version: Long,
    val productType: String,
    val categoryId: Long?,
    val name: String,
    val status: Product.Status,
    val images: List<ProductImage>,
    val videoUrl: String?,
    val score: Float?,
    val variants: List<PublishedVariantSummary>,
    val createdAt: LocalDateTime?,
    val updatedAt: LocalDateTime?,
)

/** 面向客户的统一商品读取服务。交易信息始终通过 SKU 返回。 */
interface ProductService {
    enum class SortBy { CREATED_AT, PRICE, SALES }

    fun listPublished(
        productTypeCode: String? = null,
        categoryId: Long? = null,
        keyword: String? = null,
        page: Int = 0,
        size: Int = 24,
        sortBy: SortBy = SortBy.CREATED_AT,
        ascending: Boolean = false,
    ): Page<PublishedProductSummary>

    fun getPublished(id: Long): Product?

    fun getAdmin(id: Long): Product?

    fun create(command: CreateProductCommand): Product

    fun update(id: Long, command: UpdateProductCommand): Product?
}
