package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.CartItem
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import top.foxball.shopmall.service.impl.ShoppingCartServiceImpl
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:cart-write;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;LOCK_TIMEOUT=20000",
    "spring.datasource.hikari.maximum-pool-size=4",
])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(ShoppingCartServiceImpl::class, AdminProductServiceImpl::class, AdminAccessService::class)
class ShoppingCartWriteIntegrationTest @Autowired constructor(
    private val cart: ShoppingCartService,
    private val carts: ShoppingCartRepository,
    private val adminProducts: AdminProductService,
    private val entityManager: EntityManager,
    dataSource: DataSource,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val jdbc = JdbcTemplate(dataSource)

    @Test
    fun `add and update preserve line identity and totals use the current price`() {
        val (customerId, variantId) = fixture()
        val original = cart.addItem(customerId, variantId, 2).items.single()
        val added = cart.addItem(customerId, variantId, 3).items.single()
        assertEquals(original.id, added.id)
        assertEquals(5, added.quantity)
        assertEquals(12, added.stock)

        transactions.executeWithoutResult {
            entityManager.find(ProductVariant::class.java, variantId).price = BigDecimal("15.00")
        }
        val updated = assertNotNull(cart.updateItem(customerId, original.id, 4))
        assertEquals(original.id, updated.items.single().id)
        assertEquals(4, updated.totalQuantity)
        assertEquals(BigDecimal("60.00"), cart.getCart(customerId).subtotal)
    }

    @Test
    fun `concurrent first adds create one cart line and accumulate both quantities`() {
        val (customerId, variantId) = fixture()
        val second = afterOverlappingWrite(
            first = { cart.addItem(customerId, variantId, 1) },
            second = { cart.addItem(customerId, variantId, 2) },
        )

        val committed = cart.getCart(customerId).items.single()
        assertEquals(3, committed.quantity)
        assertEquals(3, second.items.single().quantity)
        assertEquals(committed.id, second.items.single().id)
    }

    @Test
    fun `waiting add includes both committed increments`() {
        val (customerId, variantId) = fixture()
        val original = cart.addItem(customerId, variantId, 2).items.single()
        val second = afterOverlappingWrite(
            first = { cart.addItem(customerId, variantId, 3) },
            second = { cart.addItem(customerId, variantId, 4) },
        )

        assertEquals(9, second.items.single().quantity)
        val committed = cart.getCart(customerId).items.single()
        assertEquals(original.id, committed.id)
        assertEquals(9, committed.quantity)
    }

    @Test
    fun `waiting cleanup preserves a committed quantity change`() {
        val (customerId, variantId) = fixture()
        cart.addItem(customerId, variantId, 2)
        val original = cart.getCart(customerId).items.single()
        val cleanup = afterOverlappingWrite(
            first = { assertNotNull(cart.updateItem(customerId, original.id, 3)) },
            second = { assertNotNull(cart.removeItem(customerId, original.id, original.quantity, assertNotNull(original.updatedAt))) },
        )

        assertEquals(3, cleanup.items.single().quantity)
        assertEquals(original.id, cleanup.items.single().id)
        assertEquals(3, cart.getCart(customerId).items.single().quantity)
    }

    @Test
    fun `sequential quantity ABA keeps the line when its persisted timestamp changed`() {
        val (customerId, variantId) = fixture()
        val original = cart.addItem(customerId, variantId, 2).items.single()
        val changed = assertNotNull(cart.updateItem(customerId, original.id, 3)).items.single()
        assertNotNull(changed.updatedAt)
        val restored = assertNotNull(cart.updateItem(customerId, original.id, 2)).items.single()
        assertNotNull(restored.updatedAt)
        assertTrue(restored.updatedAt != original.updatedAt)

        val cleanup = cart.removeItem(
            customerId,
            original.id,
            expectedQuantity = original.quantity,
            expectedUpdatedAt = original.updatedAt,
        )

        assertEquals(2, assertNotNull(cleanup).items.single().quantity)
        assertEquals(original.id, cart.getCart(customerId).items.single().id)
    }

    @Test
    fun `waiting add discards a cart item already loaded independently in the same transaction`() {
        val (customerId, variantId) = fixture()
        val original = cart.addItem(customerId, variantId, 2).items.single()
        val second = afterOverlappingWrite(
            first = { cart.addItem(customerId, variantId, 3) },
            second = {
                val cached = assertNotNull(entityManager.find(CartItem::class.java, original.id))
                assertEquals(2, cached.quantity)
                cart.addItem(customerId, variantId, 4)
            },
        )

        assertEquals(9, second.items.single().quantity)
        assertEquals(9, cart.getCart(customerId).items.single().quantity)
    }

    @Test
    fun `same transaction checkout cleanup processes several lines against the committed cart`() {
        val (customerId, firstVariant, secondVariant, thirdVariant) = fixture()
        cart.addItem(customerId, firstVariant, 2)
        cart.addItem(customerId, secondVariant, 1)
        cart.addItem(customerId, thirdVariant, 4)
        val originalItems = cart.getCart(customerId).items.associateBy { it.variantId }
        val changed = originalItems.getValue(firstVariant)
        val removed = originalItems.getValue(secondVariant)
        val matched = originalItems.getValue(thirdVariant)
        val cleanup = afterOverlappingWrite(
            first = {
                assertNotNull(cart.updateItem(customerId, changed.id, 3))
                assertNotNull(cart.removeItem(customerId, removed.id))
            },
            second = {
                assertEquals(3, cart.getCart(customerId).items.size)
                val customer = entityManager.find(User::class.java, customerId)
                val current = assertNotNull(cart.removeItem(customerId, changed.id, changed.quantity, assertNotNull(changed.updatedAt)))
                assertEquals(listOf(changed.id, matched.id), current.items.map { it.id })
                assertTrue(entityManager.contains(customer))
                customer.firstName = "Checkout customer"
                assertNotNull(cart.removeItem(customerId, removed.id, removed.quantity, assertNotNull(removed.updatedAt)))
                assertNotNull(cart.removeItem(customerId, matched.id, matched.quantity, assertNotNull(matched.updatedAt)))
            },
        )

        val preserved = cleanup.items.single()
        assertEquals(changed.id, preserved.id)
        assertEquals(3, preserved.quantity)
        val committed = cart.getCart(customerId).items.single()
        assertEquals(changed.id, committed.id)
        assertEquals(3, committed.quantity)
        assertEquals("Checkout customer", transactions.execute {
            entityManager.find(User::class.java, customerId).firstName
        })
    }

    @Test
    fun `waiting clear removes all committed lines and can be repeated`() {
        val (customerId, firstVariant, secondVariant) = fixture()
        val original = cart.addItem(customerId, firstVariant, 2).items.single()
        val cleared = afterOverlappingWrite(
            first = { cart.addItem(customerId, secondVariant, 3) },
            second = {
                assertEquals(original.id, cart.getCart(customerId).items.single().id)
                cart.clearCart(customerId)
            },
        )

        assertTrue(cleared.items.isEmpty())
        assertTrue(cart.getCart(customerId).items.isEmpty())
        assertTrue(cart.clearCart(customerId).items.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `product archive and first cart add serialize in either commit order`(addFirst: Boolean) {
        val (customerId, variantId, _, _, productId) = fixture()
        if (addFirst) {
            val deleted = afterOverlappingWrite(
                first = { assertEquals(variantId, cart.addItem(customerId, variantId, 1).items.single().variantId) },
                second = { adminProducts.softDelete(listOf(productId)) },
            )
            assertEquals(1, deleted)
        } else {
            val failure = assertFailsWith<ExecutionException> {
                afterOverlappingWrite(
                    first = { assertEquals(1, adminProducts.softDelete(listOf(productId))) },
                    second = { cart.addItem(customerId, variantId, 1) },
                )
            }
            assertIs<ResourceNotFoundException>(failure.cause)
            assertNull(carts.findDetailedByCustomerId(customerId))
        }
        assertNotNull(transactions.execute { entityManager.find(Product::class.java, productId).deletedAt })
        assertTrue(cart.getCart(customerId).items.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `permanent deletion waits for a customer clearing or removing cart lines`(clear: Boolean) {
        val fixture = fixture()
        val customerId = fixture.customerId
        val item = cart.addItem(customerId, fixture.firstVariantId, 2).items.single()
        transactions.executeWithoutResult {
            entityManager.find(Product::class.java, fixture.productId).apply {
                status = Product.Status.INACTIVE
                deletedAt = LocalDateTime.now()
            }
        }

        val deleted = afterOverlappingWrite(
            first = { assertNotNull(carts.lockCartIdByCustomerId(customerId)) },
            second = { adminProducts.permanentlyDelete(listOf(fixture.productId)) },
            beforeFirstCommit = {
                val updated = if (clear) cart.clearCart(customerId) else assertNotNull(cart.removeItem(customerId, item.id))
                assertTrue(updated.items.isEmpty())
            },
        )

        assertEquals(1, deleted)
        assertTrue(cart.getCart(customerId).items.isEmpty())
        assertNull(transactions.execute { entityManager.find(Product::class.java, fixture.productId) })
    }

    private fun <T : Any> afterOverlappingWrite(
        first: () -> Unit,
        second: () -> T,
        beforeFirstCommit: () -> Unit = {},
    ): T {
        val firstSession = CompletableFuture<Int>()
        val releaseFirst = CountDownLatch(1)
        val secondSession = CompletableFuture<Int>()
        return Executors.newFixedThreadPool(2).use { workers ->
            val firstResult = workers.submit {
                transactions.executeWithoutResult {
                    val sessionId = (entityManager.createNativeQuery("select SESSION_ID()").singleResult as Number).toInt()
                    first()
                    firstSession.complete(sessionId)
                    assertTrue(releaseFirst.await(15, SECONDS), "First writer did not receive the commit signal")
                    beforeFirstCommit()
                }
            }
            try {
                val blockerId = firstSession.get(8, SECONDS)
                val secondResult = workers.submit<T> {
                    requireNotNull(transactions.execute {
                        val sessionId = entityManager.createNativeQuery("select SESSION_ID()").singleResult as Number
                        secondSession.complete(sessionId.toInt())
                        second()
                    })
                }
                val sessionId = secondSession.get(5, SECONDS)
                val deadline = System.nanoTime() + SECONDS.toNanos(5)
                var lockWaitObserved = false
                while (System.nanoTime() < deadline && !secondResult.isDone) {
                    val blockers = jdbc.queryForList(
                        "select BLOCKER_ID from INFORMATION_SCHEMA.SESSIONS where SESSION_ID = ?",
                        Int::class.javaObjectType,
                        sessionId,
                    )
                    if (blockerId in blockers) {
                        lockWaitObserved = true
                        break
                    }
                    MILLISECONDS.sleep(10)
                }
                if (secondResult.isDone) secondResult.get()
                assertTrue(lockWaitObserved, "H2 did not observe the second transaction waiting for the first")
                releaseFirst.countDown()
                firstResult.get(10, SECONDS)
                secondResult.get(10, SECONDS)
            } finally {
                releaseFirst.countDown()
            }
        }
    }

    private fun fixture(): Fixture = requireNotNull(transactions.execute {
        val key = UUID.randomUUID().toString().take(8)
        val customer = User(username = "cart-$key", email = "cart-$key@example.invalid")
        entityManager.persist(customer)
        val type = ProductType(code = "CART_${key.uppercase()}", name = "Cart test category")
        entityManager.persist(type)
        val product = Product(productType = type, name = "Cart test product", status = Product.Status.ACTIVE)
        val variants = listOf("Black", "Blue", "White").map { color ->
            ProductVariant(
                sku = "CART-$key-$color",
                color = color,
                price = BigDecimal("12.50"),
                warehouseVolume = 12,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = color,
            ).also(product::addVariant)
        }
        entityManager.persist(product)
        entityManager.flush()
        Fixture(
            requireNotNull(customer.id),
            requireNotNull(variants[0].id),
            requireNotNull(variants[1].id),
            requireNotNull(variants[2].id),
            requireNotNull(product.id),
        )
    })

    private data class Fixture(
        val customerId: Long,
        val firstVariantId: Long,
        val secondVariantId: Long,
        val thirdVariantId: Long,
        val productId: Long,
    )
}
