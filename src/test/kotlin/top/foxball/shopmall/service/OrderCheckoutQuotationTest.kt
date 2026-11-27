package top.foxball.shopmall.service

import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.config.ShippingPolicy
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.InsufficientStockException
import top.foxball.shopmall.handler.OrderProcessingException
import top.foxball.shopmall.handler.OrderSubmissionRejectedException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import top.foxball.shopmall.service.impl.CheckoutAmountOutOfRangeException
import top.foxball.shopmall.service.impl.CheckoutPricing
import top.foxball.shopmall.service.impl.CheckoutQuoteConflictException
import top.foxball.shopmall.service.impl.CheckoutQuoteService
import top.foxball.shopmall.service.impl.OrderServiceImpl
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import top.foxball.shopmall.support.NoOpTransactionManager
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.Optional
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class OrderCheckoutQuotationTest {
    private val orders = mock(OrderRepository::class.java)
    private val items = mock(OrderItemRepository::class.java)
    private val products = mock(ProductRepository::class.java)
    private val variants = mock(ProductVariantRepository::class.java)
    private val users = mock(UserRepository::class.java)
    private val addresses = mock(UserService::class.java)
    private val idempotency = mock(OrderIdempotencyService::class.java)
    private val issuedKeys = mock(OrderIdempotencyKeyService::class.java)
    private val quotes = mock(CheckoutQuoteService::class.java)
    private val numberGenerator = mock(OrderNoGenerator::class.java)
    private val objectMapper = ObjectMapper()
    private val customer = User(id = 7, emailVerified = true)
    private val testShippingPolicy = ShippingPolicy(
        policies = mapOf(
            "US" to ShippingPolicy.CountryPolicy(
                fee = BigDecimal.ZERO,
                freeShippingThreshold = BigDecimal.ZERO,
            ),
        ),
    )
    private val address = DeliveryAddressItem(name = "Test Buyer", country = "US", city = "Seattle", address1 = "1 Market Street")
    private val command = PlaceOrderCommand(
        items = listOf(OrderLineCommand(10, 3)),
        addressId = address.id,
        currency = "CNY",
        quoteId = UUID.randomUUID(),
    )
    private val service = OrderServiceImpl(
        orders, items, mock(ShipmentItemRepository::class.java), variants, users, addresses,
        mock(AdminAccessService::class.java), mock(DomainEventPublisher::class.java), mock(OrderPaymentService::class.java),
        idempotency, issuedKeys, numberGenerator, OrderProperties(), objectMapper,
        Clock.fixed(Instant.parse("2026-11-22T03:00:00Z"), ZoneOffset.UTC),
        mock(OutboxEventRepository::class.java), products, mock(CheckoutCancellationGuard::class.java),
        NoOpTransactionManager(), shippingPolicy = testShippingPolicy, checkoutQuoteService = quotes,
    )

    @Test
    fun `order writes the confirmed CNY amount and currency into the order and item snapshots`() {
        stubNewOrder()
        val sourcePrices = stubCatalog()
        val shippingAddress = OrderShippingAddress(
            name = address.name, country = address.country, city = address.city, address1 = address.address1,
        )
        val pricing = CheckoutPricing.calculate(CheckoutCurrency.CNY, BigDecimal("7.015"), command.items, sourcePrices)
        `when`(addresses.getDeliveryAddress(7, address.id)).thenReturn(address)
        `when`(
            quotes.validate(
                7, requireNotNull(command.quoteId), address.id, shippingAddress, CheckoutCurrency.CNY, command.items,
                sourcePrices, mapOf(10L to CheckoutVariantOptions("SKU-10", "Blue", null, emptyMap())),
                testShippingPolicy.fingerprint("US"),
            ),
        ).thenReturn(pricing)
        `when`(numberGenerator.next()).thenReturn("ORDER-CNY")
        `when`(orders.saveAndFlush(any(OrderEntity::class.java))).thenAnswer {
            it.getArgument<OrderEntity>(0).apply { id = 101 }
        }
        `when`(variants.decrementStock(10, 3)).thenReturn(1)

        TransactionSynchronizationManager.initSynchronization()
        try {
            val result = service.placeOrder(7, command, "retry-key")
            assertEquals("CNY", result.order.currency)
            assertEquals("alipay", result.order.paymentProvider)
            assertEquals(BigDecimal("7.015"), result.order.checkoutFxRate)
            assertEquals(BigDecimal("21.06"), result.order.totalAmount)
            val line = result.items.single()
            assertEquals(BigDecimal("7.02"), line.unitPrice)
            assertEquals(BigDecimal("21.06"), line.lineTotal)
            assertEquals("CNY", objectMapper.readTree(line.productSnapshot).get("currency").asString())
            verify(idempotency).recordOrderNo(7, "retry-key", OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY), "ORDER-CNY")
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `CNY placement without a quote is rejected before inventory is loaded`() {
        stubNewOrder()
        assertFailsWith<CheckoutQuoteConflictException> {
            service.placeOrder(7, command.copy(quoteId = null), "retry-key")
        }
        verifyNoInteractions(quotes, addresses, variants, products)
    }

    @Test
    fun `a quoted order with an address owned by another customer fails before any order or stock writes`() {
        stubNewOrder()
        stubCatalog()
        `when`(addresses.getDeliveryAddress(7, address.id)).thenThrow(ForbiddenException("Address belongs to another customer"))

        assertFailsWith<CheckoutQuoteConflictException> { service.placeOrder(7, command, "retry-key") }
        verifyNoInteractions(items, quotes, numberGenerator)
        verify(variants, never()).decrementStock(10, 3)
    }

    @Test
    fun `USD quote and unquoted submit both reject an order total below Stripe minimum before stock changes`() {
        val usdOrder = command.copy(items = listOf(OrderLineCommand(10, 1)), currency = "USD", quoteId = null)
        val hash = OrderIdempotencyService.requestHash(usdOrder, CheckoutCurrency.USD)
        `when`(idempotency.acquire(7, "retry-key", hash))
            .thenReturn(OrderIdempotencyService.Acquisition.Acquired("key", "lease", hash))
        stubNewOrder()
        stubCatalog(sourcePrice = BigDecimal("0.49"))
        `when`(users.findById(7)).thenReturn(Optional.of(customer))
        `when`(addresses.getDeliveryAddress(7, address.id)).thenReturn(address)

        val usdQuote = QuoteOrderCommand(usdOrder.items, address.id, "USD")
        assertFailsWith<CheckoutAmountOutOfRangeException> { service.quoteOrder(7, usdQuote) }
        assertFailsWith<CheckoutAmountOutOfRangeException> { service.placeOrder(7, usdOrder, "retry-key") }

        verify(variants, never()).decrementStock(10, 1)
        verifyNoInteractions(items, numberGenerator)
    }

    @Test
    fun `quote refuses aggregated quantities above current inventory`() {
        stubCatalog(stock = 2)
        `when`(users.findById(7)).thenReturn(Optional.of(customer))
        `when`(addresses.getDeliveryAddress(7, address.id)).thenReturn(address)
        val request = QuoteOrderCommand(listOf(OrderLineCommand(10, 1), OrderLineCommand(10, 2)), address.id, "USD")

        assertFailsWith<InsufficientStockException> { service.quoteOrder(7, request) }
        verifyNoInteractions(quotes, orders, items)
    }

    @Test
    fun `stock falling below the quoted quantity rejects before any order or inventory writes`() {
        stubNewOrder()
        stubCatalog(stock = 2)
        val hash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        val lease = OrderIdempotencyService.Acquisition.Acquired("key", "lease", hash)
        `when`(idempotency.reject(lease, CheckoutQuoteConflictException().message)).thenReturn(true)

        assertFailsWith<CheckoutQuoteConflictException> { service.placeOrder(7, command, "retry-key") }
        verifyNoInteractions(items, numberGenerator)
        verify(variants, never()).decrementStock(10, 3)
        verify(issuedKeys).consume(7, "retry-key")
    }

    @Test
    fun `pending replay does not consume the original key or revalidate a quote`() {
        val hash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        `when`(idempotency.acquire(7, "retry-key", hash)).thenReturn(OrderIdempotencyService.Acquisition.Pending(hash))

        assertFailsWith<OrderProcessingException> { service.placeOrder(7, command, "retry-key") }
        verifyNoInteractions(quotes, issuedKeys, users, variants, orders)
    }

    @Test
    fun `a stored stale quote rejection preserves its reason only for the matching request`() {
        val changed = command.copy(quoteId = UUID.randomUUID())
        val hash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        val changedHash = OrderIdempotencyService.requestHash(changed, CheckoutCurrency.CNY)
        val rejection = OrderIdempotencyService.Acquisition.Rejected(CheckoutQuoteConflictException().message, hash)
        `when`(idempotency.acquire(7, "retry-key", hash)).thenReturn(rejection)
        `when`(idempotency.acquire(7, "retry-key", changedHash)).thenReturn(rejection)

        assertFailsWith<CheckoutQuoteConflictException> { service.placeOrder(7, command, "retry-key") }
        val mismatch = assertFailsWith<IdempotencyConflictException> { service.placeOrder(7, changed, "retry-key") }
        assertEquals(IdempotencyConflictException.REQUEST_MISMATCH_MESSAGE, mismatch.message)
        verifyNoInteractions(quotes, issuedKeys, users, addresses, variants, products, orders, items, numberGenerator)
    }

    @Test
    fun `terminal replay is classified only when its stored request matches`() {
        val hash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        val reason = "收货地址不存在"
        `when`(idempotency.acquire(7, "retry-key", hash)).thenReturn(
            OrderIdempotencyService.Acquisition.Rejected(reason, hash),
            OrderIdempotencyService.Acquisition.Rejected(reason, null),
        )

        val rejected = assertFailsWith<OrderSubmissionRejectedException> { service.placeOrder(7, command, "retry-key") }
        assertEquals(reason, rejected.message)
        assertFailsWith<IdempotencyConflictException> { service.placeOrder(7, command, "retry-key") }
        verifyNoInteractions(quotes, issuedKeys, users, addresses, variants, products, orders, items, numberGenerator)
    }

    @Test
    fun `hashed Redis replay bypasses quote expiry and rejects changes to currency or quote`() {
        val hash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        val changedCurrency = command.copy(currency = "USD")
        val changedQuote = command.copy(quoteId = UUID.randomUUID())
        for (request in listOf(command, changedCurrency, changedQuote)) {
            val requestCurrency = CheckoutCurrency.valueOf(requireNotNull(request.currency))
            `when`(idempotency.acquire(7, "retry-key", OrderIdempotencyService.requestHash(request, requestCurrency)))
                .thenReturn(OrderIdempotencyService.Acquisition.Completed("ORDER-CNY", hash))
        }
        val order = OrderEntity(id = 101, orderNo = "ORDER-CNY", customerId = 7, currency = "CNY")
        `when`(orders.findByOrderNoAndCustomerId("ORDER-CNY", 7)).thenReturn(order)
        `when`(items.findAllByOrder_IdOrderByVariantIdAsc(101)).thenReturn(emptyList<OrderItem>())

        assertEquals(order, service.placeOrder(7, command, "retry-key").order)
        assertFailsWith<IdempotencyConflictException> {
            service.placeOrder(7, changedCurrency, "retry-key")
        }
        assertFailsWith<IdempotencyConflictException> {
            service.placeOrder(7, changedQuote, "retry-key")
        }
        verifyNoInteractions(quotes, addresses, variants, products, issuedKeys)
    }

    @Test
    fun `legacy Redis completion verifies its database fingerprint before returning the order`() {
        val legacy = command.copy(currency = null, quoteId = null)
        val expectedHash = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest("10:3;|${address.id}|".toByteArray()),
        )
        val legacyHash = OrderIdempotencyService.requestHash(legacy, CheckoutCurrency.USD)
        assertEquals(expectedHash, legacyHash)
        val quotedUsd = legacy.copy(quoteId = UUID.randomUUID())
        val quotedUsdHash = OrderIdempotencyService.requestHash(quotedUsd, CheckoutCurrency.USD)
        assertNotEquals(legacyHash, quotedUsdHash)
        for (hash in listOf(legacyHash, quotedUsdHash)) {
            `when`(idempotency.acquire(7, "retry-key", hash))
                .thenReturn(OrderIdempotencyService.Acquisition.Completed("ORDER-USD"))
        }
        `when`(idempotency.replayOrderNo(7, "retry-key", legacyHash)).thenReturn("ORDER-USD")
        `when`(idempotency.replayOrderNo(7, "retry-key", quotedUsdHash)).thenThrow(IdempotencyConflictException())
        val order = OrderEntity(id = 101, orderNo = "ORDER-USD", customerId = 7)
        `when`(orders.findByOrderNoAndCustomerId("ORDER-USD", 7)).thenReturn(order)
        `when`(items.findAllByOrder_IdOrderByVariantIdAsc(101)).thenReturn(emptyList<OrderItem>())

        assertEquals(order, service.placeOrder(7, legacy, "retry-key").order)
        assertFailsWith<IdempotencyConflictException> {
            service.placeOrder(7, quotedUsd, "retry-key")
        }
        verify(idempotency).replayOrderNo(7, "retry-key", legacyHash)
        verifyNoInteractions(quotes, addresses, variants, products, issuedKeys)
    }

    @Test
    fun `database replay during Redis outage bypasses current quote and quantity limits`() {
        val previousRequest = command.copy(items = listOf(OrderLineCommand(10, 60), OrderLineCommand(10, 40)))
        val hash = OrderIdempotencyService.requestHash(previousRequest, CheckoutCurrency.CNY)
        `when`(idempotency.acquire(7, "retry-key", hash))
            .thenThrow(RedisConnectionFailureException("Redis unavailable"))
        `when`(idempotency.replayOrderNo(7, "retry-key", hash)).thenReturn("ORDER-CNY")
        val order = OrderEntity(id = 101, orderNo = "ORDER-CNY", customerId = 7, currency = "CNY")
        `when`(orders.findByOrderNoAndCustomerId("ORDER-CNY", 7)).thenReturn(order)
        `when`(items.findAllByOrder_IdOrderByVariantIdAsc(101)).thenReturn(emptyList<OrderItem>())

        assertEquals(order, service.placeOrder(7, previousRequest, "retry-key").order)
        verifyNoInteractions(quotes, addresses, variants, products, issuedKeys)
    }

    private fun stubNewOrder() {
        val quotedHash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.CNY)
        val unquotedHash = OrderIdempotencyService.requestHash(command.copy(quoteId = null), CheckoutCurrency.CNY)
        for (hash in listOf(quotedHash, unquotedHash)) {
            `when`(idempotency.acquire(7, "retry-key", hash))
                .thenReturn(OrderIdempotencyService.Acquisition.Acquired("key", "lease", hash))
        }
        `when`(issuedKeys.isValidFor(7, "retry-key")).thenReturn(true)
        `when`(users.findByIdForUpdate(7)).thenReturn(customer)
        `when`(orders.findByCustomerIdOrderByCreatedAtDesc(7, PageRequest.of(0, 1))).thenReturn(Page.empty())
    }

    private fun stubCatalog(stock: Int = 10, sourcePrice: BigDecimal = BigDecimal("1.00")): Map<Long, BigDecimal> {
        val product = Product(
            id = 100, productType = ProductType(id = 1, code = "DRESS"), name = "Dress", status = Product.Status.ACTIVE,
        )
        val variant = ProductVariant(
            id = 10, sku = "SKU-10", color = "Blue", price = sourcePrice,
            warehouseVolume = stock, status = ProductVariant.Status.ACTIVE, optionSignature = "BLUE",
        ).also(product::addVariant)
        `when`(variants.findProductIdsByVariantIds(listOf(10L))).thenReturn(listOf(100L))
        `when`(products.findAllByIdForUpdate(listOf(100L))).thenReturn(listOf(product))
        `when`(variants.findAllByIdForUpdate(listOf(10L))).thenReturn(listOf(variant))
        `when`(variants.findAllById(listOf(10L))).thenReturn(listOf(variant))
        return mapOf(10L to sourcePrice)
    }
}
