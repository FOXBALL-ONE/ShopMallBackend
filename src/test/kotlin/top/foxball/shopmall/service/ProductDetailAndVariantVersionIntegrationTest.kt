package top.foxball.shopmall.service

import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import top.foxball.shopmall.config.FileConfig
import top.foxball.shopmall.controller.ProductController
import top.foxball.shopmall.entity.jdbc.CareInstruction
import top.foxball.shopmall.entity.jdbc.MaterialComponent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductAttribute
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ProductVariantAttribute
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.service.impl.ProductServiceImpl
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@DataJpaTest(
    showSql = false,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:product-detail-version;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=top.foxball.shopmall.service.ProductDetailStatementInspector",
    ],
)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import(FileConfig::class, ProductServiceImpl::class, ProductVariantServiceImpl::class, AttributeValidationService::class, OptionSignatureService::class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProductDetailAndVariantVersionIntegrationTest @Autowired constructor(
    private val products: ProductRepository,
    private val types: ProductTypeRepository,
    private val variants: ProductVariantRepository,
    private val productService: ProductService,
    private val variantService: ProductVariantService,
    private val transactionManager: PlatformTransactionManager,
) {
    @Test
    fun `published detail loads each SKU once with complete collections and bounded queries`() {
        val product = createProduct(variantCount = 200, detailCollections = true)
        val statements = mutableListOf<String>()
        ProductDetailStatementInspector.captured.set(statements)
        val loaded = try {
            assertNotNull(productService.getPublished(requireNotNull(product.id)))
        } finally {
            ProductDetailStatementInspector.captured.remove()
        }

        // All collections must still be readable after the service transaction closes.
        assertEquals(200, loaded.variants.size)
        assertEquals(200, loaded.variants.map { it.id }.distinct().size)
        assertEquals(2_000, loaded.variants.sumOf { it.warehouseVolume })
        assertEquals(600L, loaded.variants.sumOf { it.salesVolume })
        assertEquals(listOf("front", "back"), loaded.images.map { it.altText })
        assertEquals(listOf("fabric", "fit"), loaded.attributes.map { it.code })
        assertTrue(loaded.variants.all { it.attributes.map { value -> value.code } == listOf("height", "length") })
        assertEquals(listOf("Soft fabric"), loaded.highlights)
        assertEquals(listOf("Cotton"), loaded.materials.map { it.name })
        assertEquals(listOf("Adjustable straps"), loaded.designAndExtras)
        assertEquals(listOf("Hand wash"), loaded.careInstructions.map { it.text })
        assertEquals(emptySet(), loaded.tags)
        assertNotNull(loaded.productType?.code)

        val selects = statements.filter { it.trimStart().startsWith("select", ignoreCase = true) }
        assertTrue(selects.size <= 11, "200 SKU detail should use batched collection loads, got ${selects.size}: $selects")
        assertFalse(selects.any { sql ->
            listOf("products_images", "products_attributes", "product_variants", "product_variant_attributes")
                .count { table -> Regex("\\b$table\\b").containsMatchIn(sql) } > 1
        }, "Independent detail collections must not be joined into a multiplied result")

        val response = ProductController(productService, ResponseBuilder()).getPublishedProduct(requireNotNull(product.id))
        val data = jacksonObjectMapper().valueToTree<JsonNode>(requireNotNull(response.body).data)
        val responseVariants: List<JsonNode> = data.path("variants").let { node ->
            List(node.size()) { index -> node.path(index) }
        }
        assertEquals(200, responseVariants.size)
        assertEquals(200, responseVariants.map { it.path("id").asLong() }.distinct().size)
        assertEquals(2_000, responseVariants.sumOf { it.path("warehouse_volume").asInt() })
        assertEquals(600L, responseVariants.sumOf { it.path("sales_volume").asLong() })
        assertTrue(responseVariants.all { it.path("attributes").size() == 2 })
        assertEquals(2, data.path("images").size())
        assertEquals(2, data.path("attributes").size())
        assertEquals("Cotton", data.path("materials").path(0).path("name").asString())
        assertEquals("Soft fabric", data.path("highlights").path(0).asString())
        assertEquals("Adjustable straps", data.path("design_and_extras").path(0).asString())
        assertEquals("Hand wash", data.path("care_instructions").path(0).asString())
    }

    @Test
    fun `independent SKU edits reject stale prices and statuses while preserving latest stock`() {
        val product = createProduct(variantCount = 1, detailCollections = false)
        val productId = requireNotNull(product.id)
        val variant = product.variants.single()
        val variantId = requireNotNull(variant.id)
        val originalVersion = product.version
        val staleInput = ProductVariantInput(
            sku = variant.sku, size = variant.size, color = variant.color, price = variant.price,
            warehouseVolume = variant.warehouseVolume, status = variant.status, displayOrder = 0, attributes = emptyList(),
        )

        // A real order reservation uses a bulk stock update without rewriting the product version.
        TransactionTemplate(transactionManager).executeWithoutResult {
            assertEquals(1, variants.decrementStock(variantId, 3))
        }
        val updated = assertNotNull(variantService.update(
            variantId, originalVersion, staleInput.copy(price = BigDecimal("30.00"), status = ProductVariant.Status.INACTIVE),
        ))
        val nextVersion = requireNotNull(updated.product).version
        assertTrue(nextVersion > originalVersion)
        assertEquals(7, updated.warehouseVolume)
        assertFailsWith<ObjectOptimisticLockingFailureException> {
            variantService.update(variantId, originalVersion, staleInput.copy(displayOrder = 1))
        }
        val afterConflict = variants.findById(variantId).orElseThrow()
        assertEquals(BigDecimal("30.00"), afterConflict.price)
        assertEquals(ProductVariant.Status.INACTIVE, afterConflict.status)
        assertEquals(7, afterConflict.warehouseVolume)
        assertEquals(0, afterConflict.displayOrder)

        val reloaded = assertNotNull(productService.getAdmin(productId))
        assertEquals(nextVersion, reloaded.version)
        val retried = assertNotNull(variantService.update(
            variantId, reloaded.version,
            staleInput.copy(price = afterConflict.price, status = afterConflict.status, displayOrder = 1),
        ))
        assertTrue(requireNotNull(retried.product).version > nextVersion)
        assertEquals(1, retried.displayOrder)
        assertEquals(7, retried.warehouseVolume)
    }

    @Test
    fun `creation and aggregate SKU replacement keep their existing contracts`() {
        val product = createProduct(variantCount = 1, detailCollections = false)
        val productId = requireNotNull(product.id)
        val initial = product.variants.single()
        val added = assertNotNull(variantService.create(productId, ProductVariantInput(
            sku = "${initial.sku}-NEW", size = "NEW", color = initial.color, price = BigDecimal("25.00"),
            warehouseVolume = 4, status = ProductVariant.Status.INACTIVE, displayOrder = 1, attributes = emptyList(),
        )))
        val beforeReplace = assertNotNull(productService.getAdmin(productId))
        val replaced = assertNotNull(variantService.replaceAll(productId, beforeReplace.variants.map { variant ->
            ProductVariantInput(
                id = requireNotNull(variant.id), sku = variant.sku, size = variant.size, color = variant.color,
                price = variant.price, warehouseVolume = 999, status = variant.status, displayOrder = variant.displayOrder,
                attributes = emptyList(),
            )
        }))
        assertEquals(setOf(initial.id, added.id), replaced.map { it.id }.toSet())
        assertEquals(10, replaced.single { it.id == initial.id }.warehouseVolume)
        assertEquals(4, replaced.single { it.id == added.id }.warehouseVolume)
        assertTrue(assertNotNull(productService.getAdmin(productId)).version > beforeReplace.version)
    }

    private fun createProduct(variantCount: Int, detailCollections: Boolean): Product {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10).uppercase()
        val type = types.saveAndFlush(ProductType(code = "DETAIL_$suffix", name = "Detail $suffix"))
        val product = Product(
            productType = type, name = "Detail $suffix",
            status = if (detailCollections) Product.Status.ACTIVE else Product.Status.INACTIVE,
            highlights = if (detailCollections) mutableListOf("Soft fabric") else mutableListOf(),
            materials = if (detailCollections) mutableListOf(MaterialComponent("Cotton", BigDecimal("100.00"))) else mutableListOf(),
            attributes = if (detailCollections) mutableListOf(ProductAttribute("fabric", "cotton"), ProductAttribute("fit", "regular")) else mutableListOf(),
            images = if (detailCollections) mutableListOf(
                ProductImage("https://example.test/$suffix/front.jpg", "front", true),
                ProductImage("https://example.test/$suffix/back.jpg", "back"),
            ) else mutableListOf(),
            designAndExtras = if (detailCollections) mutableListOf("Adjustable straps") else mutableListOf(),
            careInstructions = if (detailCollections) mutableListOf(CareInstruction("Hand wash")) else mutableListOf(),
        )
        repeat(variantCount) { index ->
            product.addVariant(ProductVariant(
                sku = "DETAIL-$suffix-$index", size = "S$index", color = "Black", price = BigDecimal("20.00"),
                warehouseVolume = 10, salesVolume = 3, status = ProductVariant.Status.ACTIVE,
                optionSignature = "detail-$suffix-$index",
                attributes = if (detailCollections) mutableListOf(
                    ProductVariantAttribute("height", "160"), ProductVariantAttribute("length", "long"),
                ) else mutableListOf(),
            ))
        }
        return products.saveAndFlush(product)
    }
}

/** Capture this test thread only; scheduler activity must not affect the query budget. */
class ProductDetailStatementInspector : StatementInspector {
    override fun inspect(sql: String): String {
        captured.get()?.add(sql)
        return sql
    }

    companion object {
        val captured = ThreadLocal<MutableList<String>>()
    }
}
