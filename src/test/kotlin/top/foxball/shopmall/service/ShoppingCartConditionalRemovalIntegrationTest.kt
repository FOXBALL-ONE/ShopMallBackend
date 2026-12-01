package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.CartItem
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ShoppingCart
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.service.impl.ShoppingCartServiceImpl
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@DataJpaTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:cart-conditional-removal;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(ShoppingCartServiceImpl::class)
class ShoppingCartConditionalRemovalIntegrationTest @Autowired constructor(
    private val service: ShoppingCartService,
    private val entityManager: EntityManager,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `legacy and stale cleanup preserve an edited line while matching and manual deletes still work`() {
        val fixture = requireNotNull(transactions.execute {
            val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
            val customer = User(email = "$suffix@example.test", username = suffix, password = "encoded-password")
            val other = User(email = "$suffix-other@example.test", username = "$suffix-other", password = "encoded-password")
            entityManager.persist(customer)
            entityManager.persist(other)
            val type = ProductType(code = "CART_${suffix.uppercase()}", name = "Cart test")
            entityManager.persist(type)
            val product = Product(productType = type, name = "Cart test", status = Product.Status.ACTIVE)
            val variant = ProductVariant(
                sku = "CART-${suffix.uppercase()}", color = "Black", price = BigDecimal("10.00"),
                warehouseVolume = 9, status = ProductVariant.Status.ACTIVE, optionSignature = suffix,
            ).also(product::addVariant)
            entityManager.persist(product)
            val cart = ShoppingCart(customer = customer)
            val item = CartItem(variant = variant, quantity = 2)
            cart.add(item)
            entityManager.persist(cart)
            entityManager.flush()
            listOf(requireNotNull(customer.id), requireNotNull(other.id), requireNotNull(item.id), requireNotNull(variant.id))
        })
        val (customerId, otherId, itemId, variantId) = fixture

        val original = service.getCart(customerId).items.single()
        val originalUpdatedAt = assertNotNull(original.updatedAt)
        service.updateItem(customerId, itemId, 3)
        service.updateItem(customerId, itemId, original.quantity)
        val restored = service.getCart(customerId).items.single()
        val restoredUpdatedAt = assertNotNull(restored.updatedAt)

        assertTrue(originalUpdatedAt != restoredUpdatedAt)
        assertEquals(restored, assertNotNull(service.removeItem(customerId, itemId, original.quantity)).items.single())
        assertEquals(restored, assertNotNull(service.removeItem(customerId, itemId, original.quantity, originalUpdatedAt)).items.single())
        assertFailsWith<ForbiddenException> { service.removeItem(otherId, itemId, original.quantity) }
        assertEquals(restored, service.getCart(customerId).items.single())

        assertTrue(assertNotNull(service.removeItem(customerId, itemId, restored.quantity, restoredUpdatedAt)).items.isEmpty())
        assertTrue(assertNotNull(service.removeItem(customerId, itemId, restored.quantity, restoredUpdatedAt)).items.isEmpty())
        assertTrue(service.getCart(customerId).items.isEmpty())

        val replacement = service.addItem(customerId, variantId, 2).items.single()
        assertTrue(assertNotNull(service.removeItem(customerId, replacement.id)).items.isEmpty())
        assertTrue(service.getCart(customerId).items.isEmpty())
    }
}
