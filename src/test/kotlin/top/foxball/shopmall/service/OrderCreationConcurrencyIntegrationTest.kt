package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.ArgumentMatchers.any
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
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.OrderProcessingException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.handler.UserDisabledException
import top.foxball.shopmall.repository.OrderIdempotencyRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import top.foxball.shopmall.service.impl.OrderServiceImpl
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    DomainEventPublisher::class,
    OptionSignatureService::class,
    OrderIdempotencyService::class,
    OrderServiceImpl::class,
    ProductVariantServiceImpl::class,
    UserServiceImpl::class,
)
class OrderCreationConcurrencyIntegrationTest @Autowired constructor(
    private val adminProductService: AdminProductService,
    private val orderService: OrderService,
    private val productVariantService: ProductVariantService,
    private val userService: UserService,
    private val orderRepository: OrderRepository,
    private val idempotencyRepository: OrderIdempotencyRepository,
    private val productRepository: ProductRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val variantRepository: ProductVariantRepository,
    private val userRepository: UserRepository,
    private val entityManager: EntityManager,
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

    private fun createFixture(): Fixture {
        val suffix = UUID.randomUUID().toString().take(8).uppercase()
        val productType = productTypeRepository.saveAndFlush(ProductType(code = "ORD_$suffix", name = "Order $suffix"))
        val product = productRepository.saveAndFlush(
            Product(productType = productType, name = "Order product $suffix", status = Product.Status.ACTIVE).apply {
                for (position in 1..2) {
                    addVariant(
                        ProductVariant(
                            sku = "ORD-$suffix-$position",
                            color = "Blue",
                            price = BigDecimal("8.00"),
                            warehouseVolume = 5,
                            status = ProductVariant.Status.ACTIVE,
                            optionSignature = "order-$position",
                        ),
                    )
                }
            },
        )
        val address = DeliveryAddressItem(
            name = "Test Customer",
            phone = "+12025550101",
            country = "US",
            city = "Seattle",
            address1 = "1 Market Street",
        )
        val customer = userRepository.saveAndFlush(
            User(
                username = "checkout-$suffix",
                email = "checkout-$suffix@example.test",
                password = "encoded-password",
                emailVerified = true,
                deliveryAddress = mutableListOf(address),
            ),
        )
        val variantId = requireNotNull(product.variants.first().id)
        `when`(orderNoGenerator.next()).thenReturn("ORDER-$suffix")
        return Fixture(
            customerId = requireNotNull(customer.id),
            productId = requireNotNull(product.id),
            variantId = variantId,
            key = UUID.randomUUID().toString(),
            command = PlaceOrderCommand(listOf(OrderLineCommand(variantId, 1)), address.id),
        )
    }

    enum class CatalogChange { DELIST, SOFT_DELETE, DISABLE_SKU }

    private data class Fixture(
        val customerId: Long,
        val productId: Long,
        val variantId: Long,
        val key: String,
        val command: PlaceOrderCommand,
    )

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OrderProperties::class)
    class Dependencies {
        @Bean
        fun clock(): Clock = Clock.systemUTC()

        @Bean
        fun objectMapper() = ObjectMapper()
    }
}
