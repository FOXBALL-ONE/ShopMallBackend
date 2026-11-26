package top.foxball.shopmall.service

import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.CartItem
import top.foxball.shopmall.entity.jdbc.ShoppingCart
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.InsufficientStockException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.ShoppingCartServiceImpl
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ShoppingCartServiceImplTest {
    private val cartRepository = mock(ShoppingCartRepository::class.java)
    private val productVariantRepository = mock(ProductVariantRepository::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val service = ShoppingCartServiceImpl(cartRepository, productVariantRepository, userRepository)

    @Test
    fun `adding a new product creates a cart item with live price totals`() {
        val variant = variant(id = 11, price = "19.95", stock = 8)
        `when`(productVariantRepository.findDetailedById(11)).thenReturn(variant)
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(null)
        `when`(userRepository.findByIdForUpdate(5)).thenReturn(User(id = 5))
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
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)

        val view = service.addItem(customerId = 5, variantId = 11, quantity = 3)

        assertEquals(5, view.items.single().quantity)
        assertEquals(BigDecimal("50.00"), view.subtotal)
    }

    @Test
    fun `rejects a quantity larger than current stock`() {
        val variant = variant(id = 11, price = "10.00", stock = 2)
        `when`(productVariantRepository.findDetailedById(11)).thenReturn(variant)
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(ShoppingCart(id = 1, customer = User(id = 5)))

        assertFailsWith<InsufficientStockException> {
            service.addItem(customerId = 5, variantId = 11, quantity = 3)
        }
    }

    @Test
    fun `rejects an item owned by another user`() {
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)

        assertFailsWith<ForbiddenException> {
            service.updateItem(customerId = 5, itemId = 999, quantity = 1)
        }
        verify(cartRepository).findByCustomerIdForUpdate(5)
    }

    @Test
    fun `returns null when the requested cart item does not exist`() {
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(null)

        assertNull(service.updateItem(customerId = 5, itemId = 999, quantity = 1))
        verify(cartRepository).findByCustomerIdForUpdate(5)
    }

    @Test
    fun `rejects removal of an item owned by another user`() {
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(ShoppingCart(id = 1, customer = User(id = 5)))
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)

        assertFailsWith<ForbiddenException> {
            service.removeItem(customerId = 5, itemId = 999)
        }
        verify(cartRepository).findByCustomerIdForUpdate(5)
    }

    @Test
    fun `conditional cleanup preserves changed quantities and removes only a matching line once`() {
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant(11, "10.00", 8), quantity = 3))
        }
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)
        `when`(cartRepository.findCustomerIdByItemId(101)).thenReturn(null)

        val changed = assertNotNull(service.removeItem(5, 101, expectedQuantity = 2))
        assertEquals(3, changed.items.single().quantity)
        val removed = assertNotNull(service.removeItem(5, 101, expectedQuantity = 3))
        assertTrue(removed.items.isEmpty())
        val repeated = assertNotNull(service.removeItem(5, 101, expectedQuantity = 3))
        assertTrue(repeated.items.isEmpty())
        verify(cartRepository).saveAndFlush(cart)
    }

    @Test
    fun `conditional cleanup returns an empty cart when no cart or item remains`() {
        `when`(cartRepository.findCustomerIdByItemId(101)).thenReturn(null)
        assertTrue(assertNotNull(service.removeItem(5, 101, expectedQuantity = 1)).items.isEmpty())
        assertNull(service.removeItem(5, 101))
    }

    @Test
    fun `conditional cleanup still rejects another users item and nonpositive quantity`() {
        `when`(cartRepository.findCustomerIdByItemId(999)).thenReturn(6)
        assertFailsWith<ForbiddenException> { service.removeItem(5, 999, expectedQuantity = 1) }
        assertFailsWith<ParamErrorException> { service.removeItem(5, 999, expectedQuantity = 0) }
    }

    @Test
    fun `manual deletion removes current quantity without an expected quantity`() {
        val cart = ShoppingCart(id = 1, customer = User(id = 5)).apply {
            add(CartItem(id = 101, variant = variant(11, "10.00", 8), quantity = 3))
        }
        `when`(cartRepository.findByCustomerIdForUpdate(5)).thenReturn(cart)
        `when`(cartRepository.saveAndFlush(cart)).thenReturn(cart)

        assertTrue(assertNotNull(service.removeItem(5, 101)).items.isEmpty())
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
