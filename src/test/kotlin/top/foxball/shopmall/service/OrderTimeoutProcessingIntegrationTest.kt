package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.transaction.TestTransaction
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.service.impl.OrderTimeoutProcessor
import top.foxball.shopmall.service.impl.OrderTimeoutScheduler
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.mockito.Mockito.`when`
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong

@DataJpaTest
@ActiveProfiles("test")
@Import(
    OrderTimeoutProcessor::class,
    DomainEventPublisher::class,
    OrderTimeoutProcessingIntegrationTest.FixedClockConfiguration::class,
)
class OrderTimeoutProcessingIntegrationTest @Autowired constructor(
    private val orderRepository: OrderRepository,
    private val itemRepository: OrderItemRepository,
    private val variantRepository: ProductVariantRepository,
    private val outboxRepository: OutboxEventRepository,
    private val entityManager: EntityManager,
    private val processor: OrderTimeoutProcessor,
    private val eventPublisher: DomainEventPublisher,
    private val clock: Clock,
) {
    @MockitoBean
    private lateinit var paymentService: OrderPaymentService

    @MockitoBean
    private lateinit var checkoutGuard: CheckoutCancellationGuard

    @org.junit.jupiter.api.BeforeEach
    fun allowTimeoutCancellationByDefault() {
        `when`(checkoutGuard.canRelease(anyLong(), any(), any())).thenReturn(true)
    }

    @Test
    fun `timeout scan includes the expiry boundary and excludes every ineligible state`() {
        val expired = createOrder("SCAN-EXPIRED", expiresAt = clock.instant().minusSeconds(1))
        val boundary = createOrder("SCAN-BOUNDARY", expiresAt = clock.instant())
        createOrder("SCAN-FUTURE", expiresAt = clock.instant().plusSeconds(1))
        createOrder("SCAN-NO-EXPIRY", expiresAt = null)
        OrderPaymentStatus.entries.filter { it != OrderPaymentStatus.PENDING_PAYMENT }.forEach { paymentStatus ->
            createOrder("SCAN-PAY-$paymentStatus", paymentStatus = paymentStatus)
        }
        OrderStatus.entries.filter { it != OrderStatus.PENDING_PAYMENT }.forEach { status ->
            createOrder("SCAN-STATUS-$status", status = status)
        }

        val ids = orderRepository.findExpiredPendingIds(clock.instant(), pageable = PageRequest.of(0, 50))

        assertEquals(listOf(expired.id, boundary.id), ids)
    }

    @Test
    fun `processing order keeps its reserved inventory and creates no timeout events`() {
        val order = createOrder("PROCESSING", paymentStatus = OrderPaymentStatus.PROCESSING)
        val variantId = requireNotNull(createInventory(order).id)
        val orderId = requireNotNull(order.id)
        entityManager.clear()

        repeat(3) { processor.cancelExpired(orderId) }

        val reloaded = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, reloaded.status)
        assertEquals(OrderPaymentStatus.PROCESSING, reloaded.paymentStatus)
        assertNull(reloaded.cancelledAt)
        assertNull(reloaded.cancelReason)
        assertEquals(5, variantRepository.findById(variantId).orElseThrow().warehouseVolume)
        assertTrue(orderEvents(orderId).isEmpty())
        assertTrue(stockMovements(variantId).isEmpty())
        verifyNoInteractions(paymentService)
    }

    @Test
    fun `real timeout CAS rejects processing that starts after the processor reads the order`() {
        val order = createOrder("PROCESSING-RACE")
        val variantId = requireNotNull(createInventory(order).id)
        val orderId = requireNotNull(order.id)
        entityManager.clear()
        val delegate = orderRepository
        // 将付款推进精确插入读取与取消之间；执行真实条件更新，无需线程或等待来制造竞争窗口。
        val racingRepository = object : OrderRepository by delegate {
            override fun lockById(id: Long): OrderEntity? {
                val stale = requireNotNull(delegate.lockById(id))
                assertEquals(OrderPaymentStatus.PENDING_PAYMENT, stale.paymentStatus)
                assertEquals(
                    1,
                    delegate.transitionPaymentStatus(
                        id,
                        OrderPaymentStatus.PENDING_PAYMENT,
                        OrderPaymentStatus.PROCESSING,
                    ),
                )
                // transitionPaymentStatus 清理持久化上下文，处理器持有的仍是修改前的快照。
                assertEquals(OrderPaymentStatus.PENDING_PAYMENT, stale.paymentStatus)
                return stale
            }
        }
        val racingProcessor = OrderTimeoutProcessor(
            racingRepository,
            itemRepository,
            variantRepository,
            paymentService,
            eventPublisher,
            clock,
            checkoutGuard,
            top.foxball.shopmall.support.NoOpTransactionManager(),
        )

        racingProcessor.cancelExpired(orderId)

        val reloaded = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, reloaded.status)
        assertEquals(OrderPaymentStatus.PROCESSING, reloaded.paymentStatus)
        assertNull(reloaded.cancelledAt)
        assertNull(reloaded.cancelReason)
        assertFalse(reloaded.paymentCancellationPending)
        assertEquals(5, variantRepository.findById(variantId).orElseThrow().warehouseVolume)
        assertTrue(orderEvents(orderId).isEmpty())
        assertTrue(stockMovements(variantId).isEmpty())
        verifyNoInteractions(paymentService)
    }

    @Test
    fun `repeated scheduler scans and stale ids restock once and persist one pair of timeout events`() {
        val order = createOrder("REPEATED-SCAN", expiresAt = clock.instant(), sessionId = "cs_repeated_scan")
        val variantId = requireNotNull(createInventory(order).id)
        val orderId = requireNotNull(order.id)
        val scheduler = OrderTimeoutScheduler(orderRepository, processor, clock)
        TestTransaction.flagForCommit()
        TestTransaction.end()

        try {
            `when`(checkoutGuard.canRelease(orderId, "cs_repeated_scan", null)).thenReturn(true)
            repeat(3) { scheduler.cancelExpiredOrders() }
            repeat(3) { processor.cancelExpired(orderId) }

            val reloaded = orderRepository.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.CANCELLED, reloaded.status)
            assertEquals(OrderPaymentStatus.CANCELLED, reloaded.paymentStatus)
            assertEquals(clock.instant(), reloaded.cancelledAt)
            assertEquals("PAYMENT_TIMEOUT", reloaded.cancelReason)
            assertTrue(reloaded.paymentCancellationPending)
            assertEquals(7, variantRepository.findById(variantId).orElseThrow().warehouseVolume)
            val events = orderEvents(orderId)
            assertEquals(2, events.size)
            assertEquals(setOf("TIMEOUT", "CANCELLED"), events.map { it.eventType }.toSet())
            events.forEach { assertEquals("{\"orderId\":$orderId}", it.payload) }
            val movement = stockMovements(variantId).single()
            assertEquals(order.orderNo, movement.orderNo)
            assertEquals(2, movement.quantityChange)
            assertEquals(OrderStockMovementKind.ORDER_TIMEOUT, movement.kind)
            assertTrue(orderRepository.findExpiredPendingIds(clock.instant(), pageable = PageRequest.of(0, 50)).isEmpty())
            val paymentCalls = mockingDetails(paymentService).invocations
            assertEquals(setOf("cancelOrRefund"), paymentCalls.map { it.method.name }.toSet())
            val compensation = paymentCalls.single { it.method.name == "cancelOrRefund" }
            assertEquals(orderId, (compensation.arguments[0] as OrderEntity).id)
            assertEquals("timeout-refund", compensation.arguments[1])
        } finally {
            removeCommittedFixtures(listOf(orderId), variantId)
        }
    }

    @Test
    fun `missing SKU records an inventory review and does not block the rest of the timeout batch`() {
        val bad = createOrder("SCAN-BAD", expiresAt = clock.instant())
        val badId = requireNotNull(bad.id)
        val missingVariantId = 999002L
        val badItem = itemRepository.saveAndFlush(
            OrderItem(
                order = bad,
                productId = 999001,
                variantId = missingVariantId,
                sku = "REMOVED-SKU",
                productSnapshot = "{}",
                unitPrice = BigDecimal("10.00"),
                quantity = 1,
                lineTotal = BigDecimal("10.00"),
            ),
        )
        val good = createOrder("SCAN-GOOD", expiresAt = clock.instant())
        val goodId = requireNotNull(good.id)
        val variantId = requireNotNull(createInventory(good).id)
        TestTransaction.flagForCommit()
        TestTransaction.end()

        try {
            val scheduler = OrderTimeoutScheduler(orderRepository, processor, clock)
            repeat(2) { scheduler.cancelExpiredOrders() }

            assertEquals(OrderStatus.CANCELLED, orderRepository.findById(badId).orElseThrow().status)
            assertEquals(OrderStatus.CANCELLED, orderRepository.findById(goodId).orElseThrow().status)
            assertEquals(7, variantRepository.findById(variantId).orElseThrow().warehouseVolume)
            val review = orderEvents(badId).single { it.eventType == PaymentInventoryReview.EVENT_TYPE }
            assertEquals(OutboxEvent.Status.NEEDS_REPLAY, review.status)
            assertEquals(
                PaymentInventoryReview(badId, bad.orderNo, badItem.id, missingVariantId, 1, PaymentInventoryOperation.RESTOCK),
                PaymentInventoryReview.decodeOrNull(review.payload, badId),
            )
            assertTrue(stockMovements(missingVariantId).isEmpty())
            assertEquals(2, stockMovements(variantId).single().quantityChange)
        } finally {
            removeCommittedFixtures(listOf(badId, goodId), variantId)
        }
    }

    @Test
    fun `atomic cancellation rejects orders whose status payment status or expiry no longer qualifies`() {
        val ineligible = mutableListOf(
            createOrder("CAS-FUTURE", expiresAt = clock.instant().plusSeconds(1)),
            createOrder("CAS-NO-EXPIRY", expiresAt = null),
        )
        OrderPaymentStatus.entries.filter { it != OrderPaymentStatus.PENDING_PAYMENT }.forEach { paymentStatus ->
            ineligible += createOrder("CAS-PAY-$paymentStatus", paymentStatus = paymentStatus)
        }
        OrderStatus.entries.filter { it != OrderStatus.PENDING_PAYMENT }.forEach { status ->
            ineligible += createOrder("CAS-STATUS-$status", status = status)
        }
        entityManager.clear()

        ineligible.forEach { original ->
            val orderId = requireNotNull(original.id)
            assertEquals(0, orderRepository.markExpiredUnpaidCancelled(orderId, clock.instant(), "PAYMENT_TIMEOUT"))
            val reloaded = orderRepository.findById(orderId).orElseThrow()
            assertEquals(original.status, reloaded.status)
            assertEquals(original.paymentStatus, reloaded.paymentStatus)
            assertEquals(original.expiresAt, reloaded.expiresAt)
            assertNull(reloaded.cancelledAt)
            assertNull(reloaded.cancelReason)
            assertFalse(reloaded.paymentCancellationPending)
        }
    }

    @Test
    fun `atomic cancellation marks pending compensation for either Stripe identifier at the expiry boundary`() {
        val orders = listOf(
            createOrder("CAS-NO-PAYMENT", expiresAt = clock.instant()),
            createOrder("CAS-SESSION", expiresAt = clock.instant(), sessionId = "cs_timeout"),
            createOrder("CAS-INTENT", expiresAt = clock.instant(), paymentIntentId = "pi_timeout"),
            createOrder(
                "CAS-BOTH",
                expiresAt = clock.instant(),
                sessionId = "cs_timeout_both",
                paymentIntentId = "pi_timeout_both",
            ),
        )
        entityManager.clear()

        orders.forEach { original ->
            val orderId = requireNotNull(original.id)
            assertEquals(1, orderRepository.markExpiredUnpaidCancelled(orderId, clock.instant(), "PAYMENT_TIMEOUT"))
            assertEquals(0, orderRepository.markExpiredUnpaidCancelled(orderId, clock.instant(), "PAYMENT_TIMEOUT"))
            val cancelled = orderRepository.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.CANCELLED, cancelled.status)
            assertEquals(OrderPaymentStatus.CANCELLED, cancelled.paymentStatus)
            assertEquals(clock.instant(), cancelled.cancelledAt)
            assertEquals("PAYMENT_TIMEOUT", cancelled.cancelReason)
            assertEquals(
                original.stripeCheckoutSessionId != null || original.paymentIntentId != null,
                cancelled.paymentCancellationPending,
            )
        }
    }

    private fun orderEvents(orderId: Long) =
        outboxRepository.findAll().filter { it.aggregateType == "ORDER" && it.aggregateId == orderId }

    private fun stockMovements(variantId: Long) = outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
        OrderStockMovement.AGGREGATE_TYPE,
        variantId,
        OrderStockMovement.EVENT_TYPE,
    ).map(OrderStockMovement::from)

    private fun removeCommittedFixtures(orderIds: List<Long>, variantId: Long) {
        TestTransaction.start()
        outboxRepository.deleteAllByAggregateTypeAndAggregateIdIn("ORDER", orderIds)
        outboxRepository.deleteAllByAggregateTypeAndAggregateIdIn(OrderStockMovement.AGGREGATE_TYPE, listOf(variantId))
        orderIds.forEach { itemRepository.deleteAllByOrderId(it) }
        orderRepository.deleteAllById(orderIds)
        TestTransaction.flagForCommit()
    }

    private fun createOrder(
        orderNo: String,
        status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PENDING_PAYMENT,
        expiresAt: Instant? = clock.instant().minusSeconds(86_400),
        sessionId: String? = null,
        paymentIntentId: String? = null,
    ): OrderEntity = orderRepository.saveAndFlush(
        OrderEntity(
            orderNo = orderNo,
            customerId = 7001,
            status = status,
            paymentStatus = paymentStatus,
            expiresAt = expiresAt,
            stripeCheckoutSessionId = sessionId,
            paymentIntentId = paymentIntentId,
            itemsSubtotal = BigDecimal("20.00"),
            totalAmount = BigDecimal("20.00"),
            shippingAddress = OrderShippingAddress(
                name = "Timeout Test",
                phone = "+12025550123",
                country = "US",
                city = "Austin",
                address1 = "1 Main St",
            ),
        ),
    )

    private fun createInventory(order: OrderEntity): ProductVariant {
        val productType = ProductType(code = "TIMEOUT_${order.id}", name = "Timeout test")
        entityManager.persist(productType)
        val product = Product(productType = productType, name = "Timeout product")
        val variant = ProductVariant(
            sku = "TIMEOUT-${order.id}",
            color = "Black",
            price = BigDecimal("10.00"),
            warehouseVolume = 5,
            status = ProductVariant.Status.ACTIVE,
            optionSignature = "color=Black",
        )
        product.addVariant(variant)
        entityManager.persist(product)
        entityManager.flush()
        itemRepository.saveAndFlush(
            OrderItem(
                order = order,
                productId = requireNotNull(product.id),
                variantId = requireNotNull(variant.id),
                sku = variant.sku,
                productSnapshot = "{}",
                unitPrice = BigDecimal("10.00"),
                quantity = 2,
                lineTotal = BigDecimal("20.00"),
            ),
        )
        return variant
    }

    @TestConfiguration(proxyBeanMethods = false)
    class FixedClockConfiguration {
        @Bean
        fun timeoutTestClock(): Clock = Clock.fixed(Instant.parse("2026-07-25T08:00:00Z"), ZoneOffset.UTC)
    }
}
