package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.InsufficientStockException
import top.foxball.shopmall.handler.OrderProcessingException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.OrderWindowLimitException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.handler.UserDisabledException
import top.foxball.shopmall.repository.OrderIdempotencyRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.CheckoutQuoteConflictException
import top.foxball.shopmall.service.impl.CheckoutQuoteService
import top.foxball.shopmall.service.impl.OrderServiceImpl
import top.foxball.shopmall.service.impl.OrderTimeoutProcessor
import top.foxball.shopmall.service.impl.PaymentTaskServiceImpl
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import top.foxball.shopmall.service.impl.ShoppingCartServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(
    OrderCreationConcurrencyIntegrationTest.Dependencies::class,
    AdminAccessService::class,
    AdminProductServiceImpl::class,
    AttributeValidationService::class,
    CheckoutQuoteService::class,
    DomainEventPublisher::class,
    OptionSignatureService::class,
    OrderIdempotencyService::class,
    OrderServiceImpl::class,
    OrderTimeoutProcessor::class,
    PaymentTaskServiceImpl::class,
    ProductVariantServiceImpl::class,
    ShoppingCartServiceImpl::class,
    SupportRoleAuthorizationStore::class,
    UserServiceImpl::class,
    CustomerReviewServiceImpl::class,
)
class OrderCreationConcurrencyIntegrationTest @Autowired constructor(
    private val adminProductService: AdminProductService,
    private val orderService: OrderService,
    private val carts: ShoppingCartService,
    private val timeoutProcessor: OrderTimeoutProcessor,
    private val productVariantService: ProductVariantService,
    private val userService: UserService,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val outboxRepository: OutboxEventRepository,
    private val idempotencyRepository: OrderIdempotencyRepository,
    private val productRepository: ProductRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val variantRepository: ProductVariantRepository,
    private val userRepository: UserRepository,
    private val entityManager: EntityManager,
    private val clock: Clock,
    private val orderProperties: OrderProperties,
    private val paymentTasks: PaymentTaskService,
    transactionManager: PlatformTransactionManager,
) {
    @MockitoBean
    private lateinit var redis: StringRedisTemplate

    @MockitoBean
    private lateinit var issuedKeys: OrderIdempotencyKeyService

    @MockitoBean
    private lateinit var orderNoGenerator: OrderNoGenerator

    @MockitoBean
    private lateinit var paymentService: OrderPaymentService

    @MockitoBean
    private lateinit var checkoutGuard: top.foxball.shopmall.service.impl.CheckoutCancellationGuard

    @MockitoBean
    private lateinit var loginTokenAuthentication: LoginTokenAuthentication

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    @MockitoBean
    private lateinit var fileService: FileService

    private val transactions = TransactionTemplate(transactionManager)

    @ParameterizedTest
    @EnumSource(CatalogChange::class)
    fun `order waits for the catalog transaction and checks the committed state`(change: CatalogChange) {
        val fixture = createFixture()
        val checkingKey = CountDownLatch(1)
        val catalogChanged = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenAnswer {
            checkingKey.countDown()
            true
        }

        Executors.newFixedThreadPool(2).use { executor ->
            val catalog = executor.submit {
                transactions.executeWithoutResult {
                    when (change) {
                        CatalogChange.DELIST -> adminProductService.updateStatus(fixture.productId, Product.Status.INACTIVE)
                        CatalogChange.SOFT_DELETE -> adminProductService.softDelete(listOf(fixture.productId))
                        CatalogChange.DISABLE_SKU -> productVariantService.updateStatuses(
                            listOf(fixture.variantId),
                            ProductVariant.Status.INACTIVE,
                        )
                    }
                    entityManager.flush()
                    catalogChanged.countDown()
                    assertTrue(allowCommit.await(10, SECONDS))
                }
            }
            try {
                assertTrue(catalogChanged.await(5, SECONDS))
                val order = executor.submit<Result<OrderView>> {
                    runCatching { orderService.placeOrder(fixture.customerId, fixture.command, fixture.key) }
                }
                assertTrue(checkingKey.await(5, SECONDS))
                assertFailsWith<TimeoutException> { order.get(1, SECONDS) }

                allowCommit.countDown()
                catalog.get(5, SECONDS)
                assertIs<ResourceNotFoundException>(order.get(5, SECONDS).exceptionOrNull())
            } finally {
                allowCommit.countDown()
            }
        }
        assertTrue(orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)).isEmpty())
        assertNull(idempotencyRepository.findByCustomerIdAndIdempotencyKey(fixture.customerId, fixture.key))
        assertEquals(5, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `pending duplicate leaves the issued key available to the first order and replays after commit`() {
        val fixture = createFixture()
        val checkingKey = CountDownLatch(1)
        val allowValidation = CountDownLatch(1)
        val issued = AtomicBoolean(true)
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenAnswer {
            checkingKey.countDown()
            assertTrue(allowValidation.await(10, SECONDS))
            issued.get()
        }
        `when`(issuedKeys.consume(fixture.customerId, fixture.key)).thenAnswer { issued.getAndSet(false) }

        Executors.newSingleThreadExecutor().use { executor ->
            val firstOrder = executor.submit<OrderView> {
                orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
            }
            try {
                assertTrue(checkingKey.await(5, SECONDS))
                assertFailsWith<OrderProcessingException> {
                    orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
                }
                assertFailsWith<IdempotencyConflictException> {
                    orderService.placeOrder(fixture.customerId, fixture.command.copy(currency = "CNY"), fixture.key)
                }
                assertTrue(issued.get())
            } finally {
                allowValidation.countDown()
            }

            val orderNo = firstOrder.get(5, SECONDS).order.orderNo
            assertEquals(orderNo, orderService.placeOrder(fixture.customerId, fixture.command, fixture.key).order.orderNo)
            assertEquals(orderNo, idempotencyRepository.findByCustomerIdAndIdempotencyKey(fixture.customerId, fixture.key)?.orderNo)
        }
        assertEquals(1, orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)).size)
        assertEquals(4, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
        assertEquals(false, issued.get())
    }

    @Test
    fun `order rechecks the customer state after taking the user lock`() {
        val fixture = createFixture()
        val acquiring = CountDownLatch(1)
        val allowAcquisition = CountDownLatch(1)
        stubRedisAcquisition {
            acquiring.countDown()
            assertTrue(allowAcquisition.await(10, SECONDS))
        }
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)

        Executors.newSingleThreadExecutor().use { executor ->
            val order = executor.submit<Result<OrderView>> {
                runCatching { orderService.placeOrder(fixture.customerId, fixture.command, fixture.key) }
            }
            try {
                assertTrue(acquiring.await(5, SECONDS))
                assertTrue(userService.deleteUserById(fixture.customerId))
            } finally {
                allowAcquisition.countDown()
            }
            assertIs<UserDisabledException>(order.get(5, SECONDS).exceptionOrNull())
        }
        assertEquals(Status.DELETED, userRepository.findById(fixture.customerId).orElseThrow().status)
        assertTrue(orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)).isEmpty())
        assertEquals(5, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `Redis lease expiry cannot create a second order after the first transaction commits`() {
        val fixture = createFixture()
        val checkingKey = CountDownLatch(1)
        val allowValidation = CountDownLatch(1)
        val secondAcquisition = CountDownLatch(1)
        val acquisitions = AtomicInteger()
        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenAnswer {
            if (acquisitions.incrementAndGet() == 2) secondAcquisition.countDown()
            "ACQUIRED"
        }
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenAnswer {
            checkingKey.countDown()
            assertTrue(allowValidation.await(10, SECONDS))
            true
        }

        Executors.newFixedThreadPool(2).use { executor ->
            val first = executor.submit<OrderView> {
                orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
            }
            assertTrue(checkingKey.await(5, SECONDS))
            val second = executor.submit<OrderView> {
                orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
            }
            try {
                assertTrue(secondAcquisition.await(5, SECONDS))
                assertFailsWith<TimeoutException> { second.get(1, SECONDS) }
            } finally {
                allowValidation.countDown()
            }
            assertEquals(first.get(5, SECONDS).order.orderNo, second.get(5, SECONDS).order.orderNo)
        }
        verify(issuedKeys, times(1)).isValidFor(fixture.customerId, fixture.key)
        assertEquals(1, orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)).size)
        assertEquals(4, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `two customers competing for the last SKU commit one order and roll back the other`() {
        data class Attempt(val customerId: Long, val key: String, val command: PlaceOrderCommand)

        val fixture = createFixture(warehouseVolumes = listOf(2, 1))
        val (commonVariantId, scarceVariantId) = fixture.variantIds
        val lines = fixture.variantIds.map { OrderLineCommand(it, 1) }
        val secondCustomer = createCustomer()
        val attempts = listOf(
            Attempt(fixture.customerId, fixture.key, fixture.command.copy(items = lines)),
            Attempt(
                requireNotNull(secondCustomer.id),
                UUID.randomUUID().toString(),
                PlaceOrderCommand(lines, secondCustomer.deliveryAddress.single().id),
            ),
        )
        val bothTransactionsEntered = CyclicBarrier(attempts.size)
        val commonStockBeforeCompletion = ConcurrentHashMap<Long, Int>()

        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenReturn("ACQUIRED")
        `when`(orderNoGenerator.next()).thenAnswer { "ORDER-${UUID.randomUUID().toString().take(24)}" }
        for ((customerId, key) in attempts) {
            `when`(issuedKeys.isValidFor(customerId, key)).thenAnswer {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive())
                TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                    override fun beforeCompletion() {
                        val stock = entityManager.createQuery(
                            "select variant.warehouseVolume from ProductVariant variant where variant.id = :variantId",
                            Int::class.javaObjectType,
                        ).setParameter("variantId", commonVariantId).singleResult
                        commonStockBeforeCompletion[customerId] = stock
                    }
                })
                bothTransactionsEntered.await(5, SECONDS)
                true
            }
        }

        val outcomes = Executors.newFixedThreadPool(attempts.size).use { executor ->
            attempts.associateWith { (customerId, key, command) ->
                executor.submit<Result<OrderView>> { runCatching { orderService.placeOrder(customerId, command, key) } }
            }.mapValues { (_, future) -> future.get(15, SECONDS) }
        }
        assertEquals(1, outcomes.values.count { it.isSuccess }, outcomes.values.toString())
        val (winner, success) = outcomes.entries.single { it.value.isSuccess }
        val (loser, failure) = outcomes.entries.single { it.value.isFailure }
        val conflict = assertIs<InsufficientStockException>(failure.exceptionOrNull())
        assertEquals("SKU 库存不足: $scarceVariantId", conflict.message)
        val order = success.getOrThrow().order

        assertEquals(0, commonStockBeforeCompletion[loser.customerId], "败单回滚前应已扣减公共 SKU")
        assertEquals(1, variantRepository.findById(commonVariantId).orElseThrow().warehouseVolume)
        assertEquals(0, variantRepository.findById(scarceVariantId).orElseThrow().warehouseVolume)
        assertEquals(
            listOf(requireNotNull(order.id)),
            orderRepository.findIdsByCustomerIdIn(attempts.map { it.customerId }),
        )
        assertEquals(order.orderNo, idempotencyRepository.findByCustomerIdAndIdempotencyKey(winner.customerId, winner.key)?.orderNo)
        assertNull(idempotencyRepository.findByCustomerIdAndIdempotencyKey(loser.customerId, loser.key))
    }

    @Test
    fun `both carts can quote the last unit but only one checkout reserves it and the winner can replay`() {
        val fixture = createFixture(warehouseVolumes = listOf(1))
        val secondCustomer = createCustomer()
        val secondCustomerId = requireNotNull(secondCustomer.id)
        val addresses = mapOf(
            fixture.customerId to fixture.command.addressId,
            secondCustomerId to secondCustomer.deliveryAddress.single().id,
        )
        val issued = addresses.keys.associateWith { UUID.randomUUID().toString() }
        val bothTransactionsEntered = CyclicBarrier(addresses.size)
        stubQuoteStorage()
        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenReturn("ACQUIRED")
        for ((customerId, key) in issued) {
            `when`(issuedKeys.isValidFor(customerId, key)).thenAnswer {
                bothTransactionsEntered.await(5, SECONDS)
                true
            }
        }

        val commands = addresses.mapValues { (customerId, addressId) ->
            val cart = carts.addItem(customerId, fixture.variantId, 1)
            val lines = cart.items.map { OrderLineCommand(it.variantId, it.quantity) }
            val quote = orderService.quoteOrder(customerId, QuoteOrderCommand(lines, addressId, "USD"))
            PlaceOrderCommand(lines, addressId, currency = quote.currency.name, quoteId = quote.quoteId)
        }
        assertEquals(1, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)

        val outcomes = Executors.newFixedThreadPool(commands.size).use { executor ->
            commands.mapValues { (customerId, command) ->
                executor.submit<Result<OrderView>> {
                    runCatching { orderService.placeOrder(customerId, command, issued.getValue(customerId)) }
                }
            }.mapValues { (_, future) -> future.get(15, SECONDS) }
        }
        assertEquals(1, outcomes.values.count { it.isSuccess }, outcomes.values.toString())
        val (winner, success) = outcomes.entries.single { it.value.isSuccess }
        val (loser, failure) = outcomes.entries.single { it.value.isFailure }
        assertIs<CheckoutQuoteConflictException>(failure.exceptionOrNull())
        val order = success.getOrThrow().order
        assertEquals(order.orderNo, orderService.placeOrder(winner, commands.getValue(winner), issued.getValue(winner)).order.orderNo)
        assertEquals(listOf(requireNotNull(order.id)), orderRepository.findIdsByCustomerIdIn(addresses.keys.toList()))
        assertNull(idempotencyRepository.findByCustomerIdAndIdempotencyKey(loser, issued.getValue(loser)))
        assertEquals(0, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
        assertEquals(false, carts.getCart(loser).items.single().purchasable)
    }

    @Test
    fun `same price SKU edit rejects the old quote while reviewed options can be ordered and replayed`() {
        val fixture = createFixture(warehouseVolumes = listOf(5))
        val quoteEntries = stubQuoteStorage()
        val newKey = UUID.randomUUID().toString()
        val checkingKey = CountDownLatch(1)
        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenReturn("ACQUIRED")
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenAnswer {
            checkingKey.countDown()
            true
        }
        `when`(issuedKeys.isValidFor(fixture.customerId, newKey)).thenReturn(true)
        val request = QuoteOrderCommand(fixture.command.items, fixture.command.addressId, "USD")
        val oldQuote = orderService.quoteOrder(fixture.customerId, request)
        val oldLine = oldQuote.items.single()
        assertEquals("Blue", oldLine.options.color)
        assertNull(oldLine.options.size)
        val oldVariant = variantRepository.findById(fixture.variantId).orElseThrow()
        val version = productRepository.findById(fixture.productId).orElseThrow().version
        val changed = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val staleCommand = fixture.command.copy(currency = "USD", quoteId = oldQuote.quoteId)

        Executors.newFixedThreadPool(2).use { executor ->
            val catalog = executor.submit {
                transactions.executeWithoutResult {
                    // Empty the SKU, correct its specification, then replenish it in the same transaction.
                    assertEquals(1, variantRepository.decreaseStock(fixture.variantId, 5))
                    requireNotNull(productVariantService.update(
                        fixture.variantId, version,
                        ProductVariantInput(
                            sku = oldVariant.sku, size = "L", color = "Red", price = oldVariant.price,
                            warehouseVolume = 0, status = oldVariant.status,
                            displayOrder = oldVariant.displayOrder, attributes = emptyList(),
                        ),
                    ))
                    assertEquals(1, variantRepository.increaseStock(fixture.variantId, 5, Int.MAX_VALUE - 5))
                    changed.countDown()
                    assertTrue(allowCommit.await(10, SECONDS))
                }
            }
            try {
                assertTrue(changed.await(5, SECONDS))
                val checkout = executor.submit<Result<OrderView>> {
                    runCatching { orderService.placeOrder(fixture.customerId, staleCommand, fixture.key) }
                }
                assertTrue(checkingKey.await(5, SECONDS))
                assertFailsWith<TimeoutException> { checkout.get(1, SECONDS) }
                allowCommit.countDown()
                catalog.get(5, SECONDS)
                assertIs<CheckoutQuoteConflictException>(checkout.get(5, SECONDS).exceptionOrNull())
            } finally {
                allowCommit.countDown()
            }
        }
        assertTrue(orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)).isEmpty())
        assertNull(idempotencyRepository.findByCustomerIdAndIdempotencyKey(fixture.customerId, fixture.key))
        assertEquals(5, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)

        val refreshed = orderService.quoteOrder(fixture.customerId, request)
        assertEquals(oldQuote.amounts, refreshed.amounts)
        assertEquals(oldLine.options.copy(color = "Red", size = "L"), refreshed.items.single().options)
        val reviewedCommand = staleCommand.copy(quoteId = refreshed.quoteId)
        val placed = orderService.placeOrder(fixture.customerId, reviewedCommand, newKey)
        val snapshot = ObjectMapper().readTree(placed.items.single().productSnapshot)
        assertEquals("Red", snapshot.get("color").asString())
        assertEquals("L", snapshot.get("size").asString())

        quoteEntries.clear()
        val replayed = orderService.placeOrder(fixture.customerId, reviewedCommand, newKey)
        assertEquals(placed.order.orderNo, replayed.order.orderNo)
        assertEquals(listOf(requireNotNull(placed.order.id)), orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)))
        assertEquals(4, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `stocked and previously ordered SKUs preserve their original specification`() {
        val fixture = createFixture(warehouseVolumes = listOf(1))
        val old = variantRepository.findById(fixture.variantId).orElseThrow()
        val product = productRepository.findById(fixture.productId).orElseThrow()
        val input = ProductVariantInput(
            sku = old.sku, size = "L", color = "Red", price = old.price, warehouseVolume = 0,
            status = old.status, displayOrder = old.displayOrder, attributes = emptyList(), id = old.id,
        )
        assertFailsWith<ParamErrorException> { productVariantService.update(fixture.variantId, product.version, input) }
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val order = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
        assertEquals(0, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
        assertFailsWith<ParamErrorException> { productVariantService.update(fixture.variantId, product.version, input) }
        assertFailsWith<ParamErrorException> { productVariantService.replaceAll(fixture.productId, listOf(input)) }
        orderService.cancel(fixture.customerId, order.order.orderNo, null)
        val current = variantRepository.findById(fixture.variantId).orElseThrow()
        assertEquals("Blue", current.color)
        assertEquals(1, current.warehouseVolume)
    }

    @Test
    fun `DB replay still finds the same customer order after completed fulfillment is archived`() {
        val fixture = createFixture()
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val placed = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
        val orderId = requireNotNull(placed.order.id)
        transactions.executeWithoutResult {
            val order = requireNotNull(orderRepository.lockById(orderId))
            order.status = OrderStatus.COMPLETED
            order.paymentStatus = OrderPaymentStatus.PAID
        }
        val adminId = saveAdmin()
        assertEquals(OrderStatus.DELETED, orderService.delete(adminId, placed.order.orderNo).status)
        val stockAfterFirstOrder = variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume
        // Redis still returns its pending value, so the retry has to find the persisted binding.
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(false)

        val replayed = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)

        assertEquals(orderId, replayed.order.id)
        assertEquals(OrderStatus.COMPLETED, replayed.order.customerFacingStatus)
        assertEquals(placed.items.single().id, replayed.items.single().id)
        assertEquals(listOf(orderId), orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)))
        assertEquals(stockAfterFirstOrder, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `recent archived cancellation still limits issuing a key and submitting with an existing key`() {
        val fixture = createFixture()
        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenReturn("ACQUIRED")
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val first = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key).order
        orderService.cancel(fixture.customerId, first.orderNo, null)
        assertEquals(OrderStatus.DELETED, orderService.delete(saveAdmin(), first.orderNo).status)

        stubQuoteStorage() // Redis has no unconsumed key for the issuance precheck.
        val keyService = OrderIdempotencyKeyService(redis, orderProperties, clock, orderRepository)
        val issuance = assertFailsWith<OrderWindowLimitException> {
            transactions.executeWithoutResult { keyService.issue(fixture.customerId) }
        }
        assertTrue(issuance.retryAfterSeconds > 0)

        val secondKey = UUID.randomUUID().toString()
        `when`(issuedKeys.isValidFor(fixture.customerId, secondKey)).thenReturn(true)
        val submission = assertFailsWith<OrderWindowLimitException> {
            orderService.placeOrder(fixture.customerId, fixture.command, secondKey)
        }
        assertTrue(submission.retryAfterSeconds > 0)
        assertNull(idempotencyRepository.findByCustomerIdAndIdempotencyKey(fixture.customerId, secondKey))
        assertEquals(listOf(requireNotNull(first.id)), orderRepository.findIdsByCustomerIdIn(listOf(fixture.customerId)))
    }

    @Test
    fun `positive adjustment reserves room for cancellation of an existing order`() {
        val fixture = createFixture(warehouseVolumes = listOf(Int.MAX_VALUE))
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val order = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key).order
        val adminId = saveAdmin()
        assertFailsWith<ParamErrorException> {
            adminProductService.adjustStock(fixture.variantId, 1, "Receiving", adminId, "near-limit")
        }
        assertEquals(OrderStatus.CANCELLED, orderService.cancel(fixture.customerId, order.orderNo, null).order.status)
        assertEquals(Int.MAX_VALUE, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `legacy stock without room for a return records the exact quantity and allows cancellation`() {
        val fixture = createFixture(warehouseVolumes = listOf(Int.MAX_VALUE))
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val order = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key).order
        val orderId = requireNotNull(order.id)
        transactions.executeWithoutResult {
            val variant = variantRepository.findById(fixture.variantId).orElseThrow()
            variant.warehouseVolume = Int.MAX_VALUE
        }

        repeat(2) {
            assertEquals(OrderStatus.CANCELLED, orderService.cancel(fixture.customerId, order.orderNo, null).order.status)
        }

        assertEquals(Int.MAX_VALUE, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
        val review = outboxRepository
            .findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, PaymentInventoryReview.EVENT_TYPE)
            .single()
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, review.status)
        val data = requireNotNull(PaymentInventoryReview.decodeOrNull(review.payload, orderId))
        assertEquals(PaymentInventoryOperation.RESTOCK, data.operation)
        assertEquals(fixture.variantId, data.variantId)
        assertEquals(fixture.command.items.single().quantity, data.quantity)
        assertEquals(listOf(OrderStockMovementKind.ORDER_RESERVATION),
            adminProductService.listOrderStockMovements(fixture.variantId, 0, 10).content.map { it.kind })
    }

    @Test
    fun `an archived order keeps its item history until failed restock is resolved`() {
        val fixture = createFixture(warehouseVolumes = listOf(Int.MAX_VALUE))
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val placed = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key)
        val order = placed.order
        val orderId = requireNotNull(order.id)
        val itemId = requireNotNull(placed.items.single().id)
        transactions.executeWithoutResult {
            variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume = Int.MAX_VALUE
        }
        orderService.cancel(fixture.customerId, order.orderNo, null)
        val review = outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
            "ORDER", orderId, PaymentInventoryReview.EVENT_TYPE,
        ).single()
        val reviewId = requireNotNull(review.id)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, review.status)
        val adminId = saveAdmin()
        assertTrue(orderService.getAdmin(adminId, order.orderNo).capabilities.canDelete)
        assertEquals(OrderStatus.DELETED, orderService.delete(adminId, order.orderNo).status)

        val blocked = orderService.getAdmin(adminId, order.orderNo)
        assertFalse(blocked.capabilities.canPermanentlyDelete)
        assertTrue(blocked.capabilities.deletionBlockReason.orEmpty().contains("库存差异"))
        assertEquals(
            blocked.capabilities,
            orderService.listAdmin(adminId, AdminOrderQuery(customerId = fixture.customerId)).content.single().adminCapabilities,
        )
        assertEquals(
            blocked.capabilities.deletionBlockReason,
            assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }.message,
        )
        assertEquals(placed.items.single().productSnapshot, blocked.items.single().productSnapshot)
        assertTrue(orderRepository.existsById(orderId))
        assertTrue(orderItemRepository.existsById(itemId))

        assertTrue(PaymentInventoryReview.isResolved(paymentTasks.resolveInventoryReview(adminId, reviewId, "已核对实物库存")))
        assertTrue(orderService.getAdmin(adminId, order.orderNo).capabilities.canPermanentlyDelete)
        orderService.permanentlyDelete(adminId, order.orderNo)
        assertFalse(orderRepository.existsById(orderId))
        assertFalse(orderItemRepository.existsById(itemId))
        assertTrue(outboxRepository.existsById(reviewId))
    }

    @Test
    fun `customer cancellation and timeout both verify the same payment but release a reservation once`() {
        val fixture = createFixture(warehouseVolumes = listOf(1))
        stubRedisAcquisition()
        `when`(issuedKeys.isValidFor(fixture.customerId, fixture.key)).thenReturn(true)
        val placed = orderService.placeOrder(fixture.customerId, fixture.command, fixture.key).order
        val orderId = requireNotNull(placed.id)
        val sessionId = "cs_${placed.orderNo}"
        transactions.executeWithoutResult {
            val order = requireNotNull(orderRepository.lockById(orderId))
            order.expiresAt = clock.instant().minusSeconds(1)
            order.stripeCheckoutSessionId = sessionId
        }
        val bothVerifying = CountDownLatch(2)
        val allowRelease = CountDownLatch(1)
        `when`(checkoutGuard.canRelease(orderId, sessionId, null)).thenAnswer {
            bothVerifying.countDown()
            assertTrue(allowRelease.await(10, SECONDS))
            true
        }

        Executors.newFixedThreadPool(2).use { executor ->
            val timeout = executor.submit { timeoutProcessor.cancelExpired(orderId) }
            val cancellation = executor.submit<OrderView> { orderService.cancel(fixture.customerId, placed.orderNo, null) }
            try {
                assertTrue(bothVerifying.await(5, SECONDS))
                assertEquals(0, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
            } finally {
                allowRelease.countDown()
            }
            timeout.get(5, SECONDS)
            assertEquals(OrderStatus.CANCELLED, cancellation.get(5, SECONDS).order.status)
        }
        val cancelled = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.CANCELLED, cancelled.paymentStatus)
        assertEquals(1, variantRepository.findById(fixture.variantId).orElseThrow().warehouseVolume)
        assertEquals(
            1,
            outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").size,
        )
        transactions.executeWithoutResult {
            outboxRepository.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, clock.instant().plusSeconds(60))
        }
        val movements = adminProductService.listOrderStockMovements(fixture.variantId, 0, 10).content
        assertEquals(listOf(1, -1), movements.map { it.quantityChange })
        assertTrue(movements.first().kind in setOf(OrderStockMovementKind.ORDER_CANCELLATION, OrderStockMovementKind.ORDER_TIMEOUT))
        assertEquals(OrderStockMovementKind.ORDER_RESERVATION, movements.last().kind)
        assertEquals(listOf(placed.orderNo, placed.orderNo), movements.map { it.orderNo })
    }

    private fun stubRedisAcquisition(beforeAcquire: () -> Unit = {}) {
        val pending = AtomicReference<String>()
        `when`(redis.execute<String>(any(), any<List<String>>(), any(), any())).thenAnswer {
            if (pending.compareAndSet(null, it.getArgument<String>(2))) {
                beforeAcquire()
                "ACQUIRED"
            } else {
                pending.get()
            }
        }
    }

    private fun stubQuoteStorage(): MutableMap<String, String> {
        val quoteEntries = ConcurrentHashMap<String, String>()
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.get(anyString())).thenAnswer { quoteEntries[it.getArgument<String>(0)] }
        doAnswer {
            quoteEntries[it.getArgument<String>(0)] = it.getArgument(1)
            null
        }.`when`(values).set(anyString(), anyString(), eq(Duration.ofMinutes(5)))
        return quoteEntries
    }

    private fun createFixture(warehouseVolumes: List<Int> = listOf(5, 5)): Fixture {
        val suffix = UUID.randomUUID().toString().take(8).uppercase()
        val productType = productTypeRepository.saveAndFlush(ProductType(code = "ORD_$suffix", name = "Order $suffix"))
        val product = productRepository.saveAndFlush(
            Product(productType = productType, name = "Order product $suffix", status = Product.Status.ACTIVE).apply {
                for ((index, warehouseVolume) in warehouseVolumes.withIndex()) {
                    val position = index + 1
                    addVariant(
                        ProductVariant(
                            sku = "ORD-$suffix-$position",
                            color = "Blue",
                            price = BigDecimal("8.00"),
                            warehouseVolume = warehouseVolume,
                            status = ProductVariant.Status.ACTIVE,
                            optionSignature = "order-$position",
                        ),
                    )
                }
            },
        )
        val customer = createCustomer(suffix)
        val variantIds = product.variants.map { requireNotNull(it.id) }.sorted()
        `when`(orderNoGenerator.next()).thenReturn("ORDER-$suffix")
        return Fixture(
            customerId = requireNotNull(customer.id),
            productId = requireNotNull(product.id),
            variantIds = variantIds,
            key = UUID.randomUUID().toString(),
            command = PlaceOrderCommand(listOf(OrderLineCommand(variantIds.first(), 1)), customer.deliveryAddress.single().id),
        )
    }

    private fun createCustomer(suffix: String = UUID.randomUUID().toString().take(8).uppercase()): User {
        val address = DeliveryAddressItem(
            name = "Test Customer",
            phone = "+12025550101",
            country = "US",
            city = "Seattle",
            address1 = "1 Market Street",
        )
        return userRepository.saveAndFlush(
            User(
                username = "checkout-$suffix",
                email = "checkout-$suffix@example.test",
                password = "encoded-password",
                emailVerified = true,
                deliveryAddress = mutableListOf(address),
            ),
        )
    }

    private fun saveAdmin(): Long {
        val suffix = UUID.randomUUID().toString().take(8)
        return requireNotNull(userRepository.saveAndFlush(User(
            username = "order-admin-$suffix", email = "order-admin-$suffix@example.test",
            password = "encoded-password", role = Role.ADMIN,
        )).id)
    }

    enum class CatalogChange { DELIST, SOFT_DELETE, DISABLE_SKU }

    private data class Fixture(
        val customerId: Long,
        val productId: Long,
        val variantIds: List<Long>,
        val key: String,
        val command: PlaceOrderCommand,
    ) {
        val variantId: Long get() = variantIds.first()
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OrderProperties::class, AlipayProperties::class)
    class Dependencies {
        @Bean
        fun clock(): Clock = Clock.systemUTC()

        @Bean
        fun objectMapper() = ObjectMapper()
    }
}
