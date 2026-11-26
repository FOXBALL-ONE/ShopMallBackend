package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductStockAdjustment
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@DataJpaTest(showSql = false)
@ActiveProfiles("test")
@Import(AdminProductServiceImpl::class, AdminAccessService::class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdminStockAdjustmentIntegrationTest @Autowired constructor(
    private val service: AdminProductService,
    private val entityManager: EntityManager,
    private val variants: ProductVariantRepository,
    private val outbox: OutboxEventRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `dashboard and product list count listed products with active low stock SKUs`() {
        val baseline = variants.countListedProductsWithLowStock(1)
        val suffix = UUID.randomUUID().toString().take(8).uppercase()
        val typeCode = "LOW_$suffix"
        val targetId = requireNotNull(transactions.execute {
            val type = ProductType(code = typeCode, name = "Low stock")
            entityManager.persist(type)
            val products = listOf(
                Product(productType = type, name = "Listed", status = Product.Status.ACTIVE),
                Product(productType = type, name = "Inactive SKU", status = Product.Status.ACTIVE),
                Product(productType = type, name = "Unlisted", status = Product.Status.INACTIVE),
                Product(productType = type, name = "Deleted", status = Product.Status.ACTIVE, deletedAt = LocalDateTime.now()),
            )
            products.forEachIndexed { index, product ->
                val amounts = if (index == 0) listOf(0, 1, 0, 2) else listOf(0)
                amounts.forEachIndexed { line, stock ->
                    val active = index != 1 && line != 2
                    product.addVariant(ProductVariant(
                        sku = "$suffix-$index-$line", color = "Color $line", optionSignature = "color=$line",
                        price = BigDecimal("10.00"), warehouseVolume = stock,
                        status = if (active) ProductVariant.Status.ACTIVE else ProductVariant.Status.INACTIVE,
                    ))
                }
                entityManager.persist(product)
            }
            entityManager.flush()
            requireNotNull(products.first().id)
        })

        val listed = service.list(typeCode, null, null, null, true, 1, AdminProductService.SortBy.NAME, true, 0, 10)
        assertEquals(baseline + 1, variants.countListedProductsWithLowStock(1))
        assertEquals(listOf(targetId), listed.content.map { it.id })
        assertEquals(2L, listed.content.single().lowStockVariantCount)
    }

    @Test
    fun `lost response returns the original stock after another sale and preserves older audit history`() {
        val (operator, first) = createFixture()
        transactions.executeWithoutResult {
            entityManager.persist(ProductStockAdjustment(
                variantId = first, operatorId = operator, reason = "Prior adjustment",
                adjustment = 1, stockBefore = 9, stockAfter = 10,
            ))
        }

        val key = "first-receipt"
        assertEquals(15, service.adjustStock(first, 5, " Delivery ", operator, key))
        transactions.executeWithoutResult {
            assertEquals(1, variants.decrementStock(first, 2))
            outbox.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, Instant.now().plusSeconds(60))
        }

        assertEquals(15, service.adjustStock(first, 5, "Delivery", operator, key))
        assertEquals(13, variants.findById(first).orElseThrow().warehouseVolume)
        val audit = service.listStockAdjustments(first, 0, 10).content
        assertEquals(listOf("Delivery", "Prior adjustment"), audit.map { it.reason })
        assertEquals(listOf(15, 10), audit.map { it.stockAfter })
    }

    @Test
    fun `batch replay compares the entire target set and request payload`() {
        val (operator, first, second) = createFixture()
        val key = "batch-receipt"
        val expected = mapOf(first to 15, second to 10)
        assertEquals(expected, service.adjustStocks(listOf(second, first), 5, "Delivery", operator, key))
        assertEquals(expected, service.adjustStocks(listOf(first, second), 5, "Delivery", operator, key))
        assertFailsWith<IdempotencyConflictException> { service.adjustStock(second, 5, "Delivery", operator, key) }
        assertFailsWith<IdempotencyConflictException> { service.adjustStocks(listOf(first, second), 5, "Correction", operator, key) }
        assertFailsWith<IdempotencyConflictException> { service.adjustStocks(listOf(first, second), 1, "Delivery", operator, key) }
        assertEquals(15, variants.findById(first).orElseThrow().warehouseVolume)
        assertEquals(10, variants.findById(second).orElseThrow().warehouseVolume)
        assertEquals(1, service.listStockAdjustments(first, 0, 10).content.size)
        assertEquals(1, service.listStockAdjustments(second, 0, 10).content.size)
    }

    @Test
    fun `concurrent submissions of the same operation persist a single adjustment`() {
        val (operator, first) = createFixture()
        val start = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { workers ->
            val requests = List(2) {
                workers.submit<Int?> {
                    start.await(5, TimeUnit.SECONDS)
                    service.adjustStock(first, 5, "Delivery", operator, "shared-receipt")
                }
            }
            assertEquals(listOf(15, 15), requests.map { it.get(10, TimeUnit.SECONDS) })
        }
        assertEquals(15, variants.findById(first).orElseThrow().warehouseVolume)
        assertEquals(1, service.listStockAdjustments(first, 0, 10).content.size)
    }

    @Test
    fun `failed batch leaves previous stock intact and does not consume the key`() {
        val (operator, first, second) = createFixture()
        val key = "shipping-adjustment"
        assertFailsWith<ParamErrorException> { service.adjustStocks(listOf(first, second), -6, "Shipping", operator, key) }
        assertEquals(10, variants.findById(first).orElseThrow().warehouseVolume)
        assertEquals(5, variants.findById(second).orElseThrow().warehouseVolume)
        assertEquals(emptyList(), service.listStockAdjustments(first, 0, 10).content)

        assertEquals(mapOf(first to 5, second to 0), service.adjustStocks(listOf(first, second), -5, "Shipping", operator, key))
    }

    private fun createFixture(): List<Long> = requireNotNull(transactions.execute {
        val suffix = UUID.randomUUID().toString().take(12).replace("-", "").uppercase()
        val operator = User(email = "$suffix@example.test", username = "admin-$suffix", password = "encoded", role = Role.ADMIN)
        val type = ProductType(code = "TA_$suffix", name = "Type $suffix")
        entityManager.persist(operator)
        entityManager.persist(type)
        val product = Product(productType = type, name = "Test product")
        val first = ProductVariant(
            sku = "$suffix-A", color = "Black", price = BigDecimal("10.00"), warehouseVolume = 10, optionSignature = "BLACK",
            status = ProductVariant.Status.ACTIVE,
        ).also(product::addVariant)
        val second = ProductVariant(
            sku = "$suffix-B", color = "Blue", price = BigDecimal("10.00"), warehouseVolume = 5, optionSignature = "BLUE",
        ).also(product::addVariant)
        entityManager.persist(product)
        entityManager.flush()
        listOf(requireNotNull(operator.id), requireNotNull(first.id), requireNotNull(second.id))
    })
}
