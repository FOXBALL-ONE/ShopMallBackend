package top.foxball.shopmall.repository

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.service.ProductDetailStatementInspector
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:product-read-performance;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.jpa.properties.hibernate.session_factory.statement_inspector=top.foxball.shopmall.service.ProductDetailStatementInspector",
])
@ActiveProfiles("test")
@MockitoBean(name = "redisMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
class ProductReadPerformanceIntegrationTest @Autowired constructor(
    private val productRepository: ProductRepository,
    private val productCategoryRepository: ProductCategoryRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val entityManager: EntityManager,
) {
    @Test
    fun `recursive category lookup returns only the selected subtree`() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
        val root = productCategoryRepository.saveAndFlush(
            ProductCategory(code = "root-$suffix", name = "Root $suffix"),
        )
        val child = productCategoryRepository.saveAndFlush(
            ProductCategory(code = "child-$suffix", name = "Child $suffix", parent = root),
        )
        val leaf = productCategoryRepository.saveAndFlush(
            ProductCategory(code = "leaf-$suffix", name = "Leaf $suffix", parent = child),
        )
        productCategoryRepository.saveAndFlush(
            ProductCategory(code = "other-$suffix", name = "Other $suffix"),
        )

        val descendantIds = productCategoryRepository.findDescendantIds(requireNotNull(child.id)).toSet()

        assertEquals(setOf(child.id, leaf.id), descendantIds)
    }

    @Test
    @Transactional
    fun `image summary preserves primary flag and image order`() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
        val productType = productTypeRepository.saveAndFlush(
            ProductType(code = "IMAGE_${suffix.uppercase()}", name = "Image Test $suffix"),
        )
        val primaryUrl = "https://example.test/$suffix/front.jpg"
        val secondaryUrl = "https://example.test/$suffix/back.jpg"
        val product = Product(
            productType = productType,
            name = "Image Candidate $suffix",
            images = mutableListOf(
                ProductImage(primaryUrl, primary = true),
                ProductImage(secondaryUrl),
            ),
        )
        product.addVariant(
            ProductVariant(
                sku = "IMAGE-$suffix",
                color = "Black",
                price = BigDecimal("19.90"),
                optionSignature = "IMAGE-$suffix",
            ),
        )
        productRepository.saveAndFlush(product)
        entityManager.clear()

        val images = productRepository.findImageSummariesByProductIds(listOf(requireNotNull(product.id)))

        assertEquals(listOf(primaryUrl to true, secondaryUrl to false), images.map { it.imageUrl to it.primary })
    }

    @Test
    @Transactional
    fun `recommendation candidate relationships load with bounded queries`() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10).uppercase()
        repeat(3) { index ->
            val productType = productTypeRepository.saveAndFlush(
                ProductType(code = "READ_${suffix}_$index", name = "Read Test $suffix $index"),
            )
            val categorySuffix = suffix.lowercase() + index
            val category = productCategoryRepository.saveAndFlush(
                ProductCategory(code = "read-$categorySuffix", name = "Read $suffix $index"),
            )
            val product = Product(
                productType = productType,
                category = category,
                name = "Read Candidate $suffix $index",
                status = Product.Status.ACTIVE,
                images = mutableListOf(ProductImage("https://example.test/$suffix/$index.jpg", primary = true)),
            )
            product.addVariant(
                ProductVariant(
                    sku = "READ-$suffix-$index",
                    color = "Black",
                    price = BigDecimal("19.90"),
                    warehouseVolume = 5,
                    status = ProductVariant.Status.ACTIVE,
                    optionSignature = "READ-$suffix-$index",
                ),
            )
            productRepository.saveAndFlush(product)
        }
        entityManager.flush()
        entityManager.clear()

        val statements = mutableListOf<String>()
        ProductDetailStatementInspector.captured.set(statements)
        val products = try {
            productRepository.findLatestRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                PageRequest.of(0, 10),
            ).also { candidates ->
                candidates.forEach { product ->
                    product.productType?.code
                    product.category?.id
                    product.images.size
                    product.variants.forEach { it.attributes.size }
                }
            }
        } finally {
            ProductDetailStatementInspector.captured.remove()
        }

        assertEquals(3, products.size)
        assertTrue(statements.isNotEmpty(), "The current thread must capture the candidate query")
        assertTrue(
            statements.size <= 5,
            "Expected candidate relationships to load in a bounded number of statements, got ${statements.size}: $statements",
        )
    }
}
