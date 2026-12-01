package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.CartItem
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ShoppingCart
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.InsufficientStockException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.ShoppingCartServiceImpl
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShoppingCartServiceImplTest {
    private val cartRepository = mock(ShoppingCartRepository::class.java)
    private val productVariantRepository = mock(ProductVariantRepository::class.java)
    private val productRepository = mock(ProductRepository::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val entityManager = mock(EntityManager::class.java)
    private val service = ShoppingCartServiceImpl(cartRepository, productVariantRepository, productRepository, userRepository, entityManager)

    init {
        `when`(productVariantRepository.findProductIdById(anyLong())).thenReturn(21)
        `when`(productRepository.findByIdForUpdate(anyLong())).thenReturn(Product(id = 21))
        `when`(userRepository.findByIdForUpdate(5)).thenReturn(User(id = 5))
    }

    @Test
    fun `adding a new product creates a cart item with live price totals`() {
        val variant = variant(id = 11, price = "19.95", stock = 8)
        `when`(productVariantRepository.findDetailedById(11)).thenReturn(variant)
        `when`(cartRepository.lockCartIdByCustomerId(5)).thenReturn(null)
        `when`(cartRepository.saveAndFlush(any(ShoppingCart::class.java))).thenAnswer { invocation ->
            invocation.getArgument<ShoppingCart>(0).apply {
                id = 1
                items.single().id = 101
            }
        }

        val view = service.addItem(customerId = 5, variantId = 11, quantity = 2)

        assertEquals(2, view.totalQuantity)
        assertEquals(BigDecimal("39.90"), view.subtotal)
        assertEquals(101, view.items.single().id)
        assertEquals("BIKINI", view.items.single().productType)
        assertTrue(view.items.single().purchasable)
    }

    @Test
    fun `adding an existing product increments its quantity`() {
        val variant = variant(id = 11, price = "10.00", stock = 8)
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant, quantity = 2))
        }
        `when`(productVariantRepository.findDetailedById(11)).thenReturn(variant)
        givenLockedCart(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)

        val view = service.addItem(customerId = 5, variantId = 11, quantity = 3)

        assertEquals(5, view.items.single().quantity)
        assertEquals(BigDecimal("50.00"), view.subtotal)
    }

    @Test
    fun `rejects a quantity larger than current stock`() {
        val variant = variant(id = 11, price = "10.00", stock = 2)
        `when`(productVariantRepository.findDetailedById(11)).thenReturn(variant)
        givenLockedCart(ShoppingCart(id = 1, customer = User(id = 5)))

        assertFailsWith<InsufficientStockException> {
            service.addItem(customerId = 5, variantId = 11, quantity = 3)
        }
    }

    @Test
    fun `rejects an item owned by another user`() {
        givenLockedCart(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)

        assertFailsWith<ForbiddenException> {
            service.updateItem(customerId = 5, itemId = 999, quantity = 1)
        }
        verify(cartRepository).lockCartIdByCustomerId(5)
    }

    @Test
    fun `returns null when the requested cart item does not exist`() {
        givenLockedCart(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(null)

        assertNull(service.updateItem(customerId = 5, itemId = 999, quantity = 1))
        verify(cartRepository).lockCartIdByCustomerId(5)
    }

    @Test
    fun `rejects removal of an item owned by another user`() {
        givenLockedCart(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)

        assertFailsWith<ForbiddenException> {
            service.removeItem(customerId = 5, itemId = 999)
        }
        verify(cartRepository).lockCartIdByCustomerId(5)
    }

    @Test
    fun `conditional cleanup requires a complete matching snapshot and removes a line once`() {
        val updatedAt = LocalDateTime.of(2026, 11, 29, 10, 20, 30, 123456000)
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant(11, "10.00", 8), quantity = 3, updatedAt = updatedAt))
        }
        givenLockedCart(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)
        `when`(cartRepository.findCustomerIdByItemId(101)).thenReturn(null)

        val changed = assertNotNull(service.removeItem(5, 101, expectedQuantity = 2, expectedUpdatedAt = updatedAt))
        assertEquals(3, changed.items.single().quantity)
        val legacy = assertNotNull(service.removeItem(5, 101, expectedQuantity = 3))
        assertEquals(3, legacy.items.single().quantity)
        val removed = assertNotNull(service.removeItem(5, 101, expectedQuantity = 3, expectedUpdatedAt = updatedAt))
        assertTrue(removed.items.isEmpty())
        val repeated = assertNotNull(service.removeItem(5, 101, expectedQuantity = 3, expectedUpdatedAt = updatedAt))
        assertTrue(repeated.items.isEmpty())
        verify(cartRepository).saveAndFlush(cart)
    }

    @Test
    fun `conditional cleanup returns an empty cart when no cart or item remains`() {
        `when`(cartRepository.lockCartIdByCustomerId(5)).thenReturn(null)
        `when`(cartRepository.findCustomerIdByItemId(101)).thenReturn(null)
        assertTrue(assertNotNull(service.removeItem(5, 101, expectedQuantity = 1)).items.isEmpty())
        assertNull(service.removeItem(5, 101))
    }

    @Test
    fun `conditional cleanup still rejects another users item and nonpositive quantity`() {
        `when`(cartRepository.lockCartIdByCustomerId(5)).thenReturn(null)
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)
        assertFailsWith<ForbiddenException> { service.removeItem(5, 999, expectedQuantity = 1) }
        assertFailsWith<ParamErrorException> { service.removeItem(5, 999, expectedQuantity = 0) }
    }

    @Test
    fun `conditional cleanup compares the item timestamp when supplied`() {
        val original = LocalDateTime.of(2026, 11, 29, 10, 20, 30, 123456000)
        val changed = LocalDateTime.of(2026, 11, 29, 10, 20, 31, 123456000)
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant(11, "10.00", 8), quantity = 2, updatedAt = changed))
        }
        givenLockedCart(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)

        val preserved = service.removeItem(5, 101, expectedQuantity = 2, expectedUpdatedAt = original)

        assertEquals(2, assertNotNull(preserved).items.single().quantity)
        assertEquals(2, cart.items.single().quantity)
        assertFailsWith<ParamErrorException> { service.removeItem(5, 101, expectedUpdatedAt = original) }
    }

    @Test
    fun `manual deletion removes current quantity without an expected quantity`() {
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant(11, "10.00", 8), quantity = 3))
        }
        givenLockedCart(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)

        assertTrue(assertNotNull(service.removeItem(5, 101)).items.isEmpty())
    }

    private fun givenLockedCart(cart: ShoppingCart) {
        val cartId = requireNotNull(cart.id)
        `when`(cartRepository.lockCartIdByCustomerId(5)).thenReturn(cartId)
        `when`(entityManager.getReference(ShoppingCart::class.java, cartId)).thenReturn(cart)
        `when`(cartRepository.findDetailedByCustomerId(5)).thenReturn(cart)
    }

    private fun variant(id: Long, price: String, stock: Int): ProductVariant {
        val product = Product(
            id = 110,
            productType = ProductType(id = 1, code = "BIKINI", name = "Bikini"),
            name = "Ocean Bikini",
            status = Product.Status.ACTIVE,
        )
        return ProductVariant(
            id = id,
            sku = "BIKINI-BLUE-M",
            color = "Blue",
            price = BigDecimal(price),
            warehouseVolume = stock,
            status = ProductVariant.Status.ACTIVE,
            optionSignature = "blue-m",
        ).also(product::addVariant)
    }
}
