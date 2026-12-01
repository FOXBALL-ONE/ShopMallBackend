package top.foxball.shopmall.service

import com.stripe.model.Refund
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.logging.LogRetentionService
import top.foxball.shopmall.logging.RuntimeLoggingManager
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.impl.AnnouncementLifecycleScheduler
import top.foxball.shopmall.service.impl.HomeRecommendationLifecycleScheduler
import top.foxball.shopmall.service.impl.OrderDeliveryReconciliationScheduler
import top.foxball.shopmall.service.impl.OrderEventConsumer
import top.foxball.shopmall.service.impl.OrderTimeoutProcessor
import top.foxball.shopmall.service.impl.OrderTimeoutScheduler
import top.foxball.shopmall.service.impl.OutboxRelayScheduler
import top.foxball.shopmall.service.impl.OutboxMessageHandler
import top.foxball.shopmall.service.impl.OutboxDeliveryLease
import top.foxball.shopmall.service.impl.ShipmentMaintenanceScheduler
import top.foxball.shopmall.service.impl.ShipmentTrackingScheduler
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentQueryRequest
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentTransaction
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeRefundDetails
import top.foxball.shopmall.service.payMent.stripe.StripeService
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@ActiveProfiles("test")
@MockitoBean(
    types = [
        RuntimeLoggingManager::class,
        LogRetentionService::class,
        OrderEventConsumer::class,
        OutboxRelayScheduler::class,
        OrderTimeoutScheduler::class,
        OrderDeliveryReconciliationScheduler::class,
        ShipmentTrackingScheduler::class,
        ShipmentMaintenanceScheduler::class,
        AnnouncementLifecycleScheduler::class,
        HomeRecommendationLifecycleScheduler::class,
    ],
)
@MockitoBean(name = "redisMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
class OrderRefundTransactionTest {
    @Autowired
    private lateinit var orderService: OrderService

    @Autowired
    private lateinit var paymentService: OrderPaymentService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var outboxRepository: OutboxEventRepository

    @Autowired
    private lateinit var outboxHandler: OutboxMessageHandler

    @Autowired
    private lateinit var webhookRepository: StripeWebhookEventRepository

    @Autowired
    private lateinit var timeoutProcessor: OrderTimeoutProcessor

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var orderProperties: OrderProperties

    @MockitoBean
    private lateinit var stripeService: StripeService

    @MockitoBean
    private lateinit var paymentIntentCoordinator: PaymentIntentCoordinator

    @MockitoBean
    private lateinit var adminAccessService: AdminAccessService

    @MockitoSpyBean
    private lateinit var eventPublisher: DomainEventPublisher

    private val createdOrderIds = mutableListOf<Long>()
    private val createdWebhookIds = mutableListOf<String>()

    @AfterEach
    fun cleanup() {
        TransactionTemplate(transactionManager).executeWithoutResult {
            if (createdOrderIds.isNotEmpty()) {
                outboxRepository.deleteAllByAggregateTypeAndAggregateIdIn("ORDER", createdOrderIds)
                orderRepository.deleteAllById(createdOrderIds)
            }
            webhookRepository.deleteAllById(createdWebhookIds)
        }
    }

    @Test
    fun `customer refund query suspends a read only caller and commits failure recovery`() {
        val order = savedOrder(OrderStatus.REFUNDING, OrderPaymentStatus.REFUNDING)
        val paymentIntentId = requireNotNull(order.paymentIntentId)
        val refundId = requireNotNull(order.stripeRefundId)
        order.refundPreviousStatus = OrderStatus.SHIPPED
        order.refundPreviousPaymentStatus = OrderPaymentStatus.PAID
        orderRepository.saveAndFlush(order)
        `when`(stripeService.listPaymentRefunds(paymentIntentId)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            assertFalse(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            listOf(
                StripeRefundDetails(
                    refund = PaymentRefund(
                        providerRefundId = refundId,
                        providerPaymentId = paymentIntentId,
                        amount = PaymentAmount(BigDecimal("39.90"), "USD"),
                        status = PaymentRefundStatus.FAILED,
                    ),
                    attemptKey = order.refundAttemptKey,
                ),
            )
        }
        assertTrue(AopUtils.isAopProxy(orderService))
        assertTrue(AopUtils.isAopProxy(paymentService))
        val result = assertNotNull(TransactionTemplate(transactionManager).apply { isReadOnly = true }.execute {
            assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            orderService.queryCustomerRefund(order.customerId, order.orderNo).also {
                assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            }
        })

        assertEquals(OrderStatus.SHIPPED, result.orderStatus)
        assertEquals(OrderPaymentStatus.PAID, result.paymentStatus)
        val persisted = orderRepository.findById(requireNotNull(order.id)).orElseThrow()
        assertEquals(OrderStatus.SHIPPED, persisted.status)
        assertEquals(OrderPaymentStatus.PAID, persisted.paymentStatus)
        assertEquals(refundId, persisted.stripeRefundId)
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
    }

    @Test
    fun `admin confirmation reconciles a processing payment with verified Stripe collection`() {
        val order = savedOrder(OrderStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING)
        val id = requireNotNull(order.id)
        val intent = requireNotNull(order.paymentIntentId)
        `when`(stripeService.provider).thenReturn(PaymentProviderId("stripe"))
        `when`(stripeService.queryPayment(PaymentQueryRequest(intent))).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            val amount = PaymentAmount(order.totalAmount, order.currency)
            PaymentTransaction(intent, amount, PaymentStatus.SUCCEEDED, amountReceived = amount)
        }

        val result = orderService.updateAdminStatus(99, order.orderNo, OrderStatus.PAID)

        assertEquals(OrderStatus.PAID, result.status)
        val persisted = orderRepository.findById(id).orElseThrow()
        assertEquals(OrderPaymentStatus.PAID, persisted.paymentStatus)
        assertNotNull(persisted.paidAt)
        verify(eventPublisher).publishInTx("ORDER", id, "PAID", "{\"orderId\":$id}")
    }

    @Test
    fun `admin confirmation cannot mark an order without any Stripe reference paid`() {
        val order = savedOrder(OrderStatus.PENDING_PAYMENT, OrderPaymentStatus.PENDING_PAYMENT)
        order.paymentIntentId = null
        orderRepository.saveAndFlush(order)

        assertFailsWith<OrderStatusException> { orderService.updateAdminStatus(99, order.orderNo, OrderStatus.PAID) }

        val persisted = orderRepository.findById(requireNotNull(order.id)).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, persisted.status)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, persisted.paymentStatus)
        assertNull(persisted.paidAt)
        verifyNoInteractions(eventPublisher, stripeService)
    }

    @Test
    fun `completed unpaid Checkout leaves pending inventory reserved through timeout processing`() {
        val order = savedOrder(OrderStatus.PENDING_PAYMENT, OrderPaymentStatus.PENDING_PAYMENT)
        val id = requireNotNull(order.id)
        val sessionId = "cs_${order.orderNo}"
        val intent = requireNotNull(order.paymentIntentId)
        val amount = PaymentAmount(order.totalAmount, order.currency)
        order.stripeCheckoutSessionId = sessionId
        order.expiresAt = Instant.EPOCH
        orderRepository.saveAndFlush(order)
        val webhook = webhookRepository.saveAndFlush(StripeWebhookEvent(
            eventId = "evt_${order.orderNo}", eventType = "checkout.session.completed",
            resourceId = sessionId, paymentIntentId = intent,
        ))
        createdWebhookIds += webhook.eventId
        `when`(stripeService.retrieveCheckoutSession(sessionId)).thenReturn(
            StripeCheckoutSession(sessionId, intent, null, "complete", null, "unpaid", amount),
        )
        `when`(stripeService.queryPayment(PaymentQueryRequest(intent))).thenReturn(
            PaymentTransaction(intent, amount, PaymentStatus.PROCESSING),
        )

        paymentService.processWebhookEvent(webhook.eventId)
        timeoutProcessor.cancelExpired(id)

        val persisted = orderRepository.findById(id).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, persisted.status)
        assertEquals(OrderPaymentStatus.PROCESSING, persisted.paymentStatus)
        assertNull(persisted.cancelledAt)
        assertNotNull(webhookRepository.findById(webhook.eventId).orElseThrow().processedAt)
        verifyNoInteractions(eventPublisher)
    }

    @Test
    fun `exhausted refund delivery is replaced once and old deliveries cannot start a different attempt`() {
        val order = savedOrder(OrderStatus.PAID, OrderPaymentStatus.PAID)
        val id = requireNotNull(order.id)
        val intent = requireNotNull(order.paymentIntentId)
        val eventType = "PAYMENT_REFUND_REQUESTED"
        val first = orderService.refund(99, order.orderNo, "original request", null).order
        val attemptKey = assertNotNull(first.refundAttemptKey)
        val exhausted = assertNotNull(
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc("ORDER", id, eventType),
        )
        val exhaustedId = requireNotNull(exhausted.id)
        repeat(orderProperties.outboxMaxAttempts) { attempt ->
            val lease = OutboxDeliveryLease("41-$attempt")
            val task = outboxRepository.findById(exhaustedId).orElseThrow()
            task.status = OutboxEvent.Status.SENT
            task.lastErrorCode = lease.value
            outboxRepository.saveAndFlush(task)
            outboxHandler.recordFailure(exhaustedId, "ProviderUnavailable", lease)
        }
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, outboxRepository.findById(exhaustedId).orElseThrow().status)

        orderService.refund(99, order.orderNo, "duplicate request", null)
        val recovery = assertNotNull(
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc("ORDER", id, eventType),
        )
        val recoveryId = requireNotNull(recovery.id)
        assertNotEquals(exhaustedId, recoveryId)
        assertEquals(OutboxEvent.Status.PENDING, recovery.status)
        assertEquals(exhausted.payload, recovery.payload)

        val repeated = orderService.refund(99, order.orderNo, null, null).order
        assertEquals(attemptKey, repeated.refundAttemptKey)
        assertEquals("original request", repeated.refundReason)
        assertEquals(recoveryId, outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
            "ORDER", id, eventType,
        )?.id)

        val providerRefund = StripeRefundDetails(
            PaymentRefund("re_${order.orderNo}", intent, PaymentAmount(order.totalAmount, order.currency), PaymentRefundStatus.PENDING),
            attemptKey,
        )
        `when`(stripeService.listPaymentRefunds(intent)).thenReturn(emptyList(), listOf(providerRefund))
        `when`(paymentIntentCoordinator.refund(intent, attemptKey)).thenReturn(Refund().apply {
            this.id = providerRefund.refund.providerRefundId
            paymentIntent = intent
            amount = providerRefund.refund.amount.value.movePointRight(2).longValueExact()
            currency = providerRefund.refund.amount.currency.lowercase()
            status = "pending"
            metadata = mapOf("refundAttemptKey" to attemptKey)
        })
        recovery.status = OutboxEvent.Status.SENT
        recovery.lastErrorCode = "OUTBOX_SENT:42-0"
        outboxRepository.saveAndFlush(recovery)
        outboxHandler.handle(recoveryId, "ORDER", id, eventType, "42-0")
        outboxHandler.handle(recoveryId, "ORDER", id, eventType, "42-0")
        verify(paymentIntentCoordinator).refund(intent, attemptKey)
        assertEquals(providerRefund.refund.providerRefundId, orderRepository.findById(id).orElseThrow().stripeRefundId)

        val persisted = orderRepository.findById(id).orElseThrow()
        persisted.status = OrderStatus.PAID
        persisted.paymentStatus = OrderPaymentStatus.PAID
        orderRepository.saveAndFlush(persisted)
        val newAttempt = assertNotNull(orderService.refund(99, order.orderNo, null, null).order.refundAttemptKey)
        assertNotEquals(attemptKey, newAttempt)

        outboxHandler.handle(exhaustedId, "ORDER", id, eventType, "41-0")

        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, outboxRepository.findById(exhaustedId).orElseThrow().status)
        verify(stripeService, times(2)).listPaymentRefunds(intent)
        verify(paymentIntentCoordinator, never()).refund(intent, newAttempt)
        val current = orderRepository.findById(id).orElseThrow()
        assertEquals(newAttempt, current.refundAttemptKey)
        assertNull(current.stripeRefundId)
        val originalNotice = outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
            "ORDER", id, "REFUND_REQUESTED_NOTICE",
        ).single()
        val snapshot = PaymentRefundNoticeCodec.decode(originalNotice.payload)
        assertEquals(attemptKey, snapshot.refundAttemptKey)
        assertEquals(providerRefund.refund.providerRefundId, snapshot.refund.providerRefundId)
        assertEquals(providerRefund.refund.amount, snapshot.refund.amount)
    }

    @Test
    fun `late successful Stripe webhook still schedules compensation after logical deletion`() {
        val order = savedOrder(OrderStatus.CANCELLED, OrderPaymentStatus.CANCELLED)
        val id = requireNotNull(order.id)
        val sessionId = "cs_${order.orderNo}"
        val intent = requireNotNull(order.paymentIntentId)
        val amount = PaymentAmount(order.totalAmount, order.currency)
        order.stripeCheckoutSessionId = sessionId
        order.refundAttemptKey = null
        order.stripeRefundId = null
        orderRepository.saveAndFlush(order)
        orderService.delete(99, order.orderNo)
        assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(99, order.orderNo) }
        val webhook = webhookRepository.saveAndFlush(StripeWebhookEvent(
            eventId = "evt_${order.orderNo}", eventType = "checkout.session.async_payment_succeeded",
            resourceId = sessionId, paymentIntentId = intent,
        ))
        createdWebhookIds += webhook.eventId
        `when`(stripeService.retrieveCheckoutSession(sessionId)).thenReturn(
            StripeCheckoutSession(sessionId, intent, null, "complete", null, "paid", amount),
        )
        `when`(stripeService.queryPayment(PaymentQueryRequest(intent))).thenReturn(
            PaymentTransaction(intent, amount, PaymentStatus.SUCCEEDED, amountReceived = amount),
        )

        paymentService.processWebhookEvent(webhook.eventId)

        val persisted = orderRepository.findById(id).orElseThrow()
        assertEquals(OrderStatus.DELETED, persisted.status)
        assertEquals(OrderStatus.CANCELLED, persisted.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.REFUNDING, persisted.paymentStatus)
        assertTrue(persisted.paymentCancellationPending)
        val attempt = assertNotNull(persisted.refundAttemptKey)
        val compensation = assertNotNull(outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
            "ORDER", id, "PAYMENT_CONFLICT_REFUND",
        ))
        assertEquals("""{"orderId":$id,"refundAttemptKey":"$attempt"}""", compensation.payload)
        assertEquals(OutboxEvent.Status.PENDING, compensation.status)
    }

    @ParameterizedTest
    @MethodSource("refundCases")
    fun `refund snapshots survive bulk flush and clear and duplicate requests keep the same attempt`(
        status: OrderStatus,
        paymentStatus: OrderPaymentStatus,
    ) {
        val order = savedOrder(status, paymentStatus)
        val orderId = requireNotNull(order.id)
        val closed = status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
        val nextStatus = if (closed) status else OrderStatus.REFUNDING
        val eventType = if (closed) "PAYMENT_CONFLICT_REFUND" else "PAYMENT_REFUND_REQUESTED"

        orderService.refund(99, order.orderNo, "requested_by_customer", "retry remaining refund")
        val first = orderRepository.findById(orderId).orElseThrow()

        assertEquals(nextStatus, first.status)
        assertEquals(OrderPaymentStatus.REFUNDING, first.paymentStatus)
        assertEquals(status, first.refundPreviousStatus)
        assertEquals(paymentStatus, first.refundPreviousPaymentStatus)
        val attempt = assertNotNull(first.refundAttemptKey)
        assertEquals(attempt, UUID.fromString(attempt).toString())
        assertNotEquals(order.refundAttemptKey, attempt)
        assertNull(first.stripeRefundId)
        assertEquals("requested_by_customer", first.refundReason)
        assertEquals("retry remaining refund", first.refundReasonDetail)
        assertNotNull(first.refundRequestedAt)
        assertEquals(closed, first.paymentCancellationPending)

        orderService.refund(99, order.orderNo, "duplicate reason", null)
        val repeated = orderRepository.findById(orderId).orElseThrow()

        assertEquals(attempt, repeated.refundAttemptKey)
        assertEquals(status, repeated.refundPreviousStatus)
        assertEquals(paymentStatus, repeated.refundPreviousPaymentStatus)
        assertEquals(first.refundRequestedAt, repeated.refundRequestedAt)
        assertEquals("requested_by_customer", repeated.refundReason)
        verify(eventPublisher, times(1)).publishInTx(
            "ORDER", orderId, eventType, """{"orderId":$orderId,"refundAttemptKey":"$attempt"}""",
        )
    }

    @Test
    fun `refund snapshots and bulk transition roll back together when queueing fails`() {
        val order = savedOrder(OrderStatus.SHIPPED, OrderPaymentStatus.PARTIALLY_REFUNDED)
        val orderId = requireNotNull(order.id)
        doThrow(IllegalStateException("outbox unavailable")).`when`(eventPublisher)
            .publishInTx(anyString(), anyLong(), anyString(), anyString())

        assertFailsWith<IllegalStateException> { orderService.refund(99, order.orderNo, null, null) }

        val persisted = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.SHIPPED, persisted.status)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, persisted.paymentStatus)
        assertEquals(order.refundAttemptKey, persisted.refundAttemptKey)
        assertEquals(order.stripeRefundId, persisted.stripeRefundId)
        assertNull(persisted.refundPreviousStatus)
        assertNull(persisted.refundPreviousPaymentStatus)
        assertNull(persisted.refundRequestedAt)
    }

    private fun savedOrder(status: OrderStatus, paymentStatus: OrderPaymentStatus): OrderEntity {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        return orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = suffix,
                customerId = 7001,
                status = status,
                paymentStatus = paymentStatus,
                itemsSubtotal = BigDecimal("39.90"),
                totalAmount = BigDecimal("39.90"),
                paymentIntentId = "pi_$suffix",
                stripeRefundId = "re_$suffix",
                refundAttemptKey = UUID.randomUUID().toString(),
                shippingAddress = OrderShippingAddress(
                    name = "Refund Test",
                    phone = "+14155550123",
                    country = "US",
                    city = "Austin",
                    address1 = "1 Main St",
                ),
            ),
        ).also { createdOrderIds += requireNotNull(it.id) }
    }

    companion object {
        @JvmStatic
        fun refundCases(): List<Arguments> =
            listOf(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
                .flatMap { status ->
                    listOf(OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED)
                        .map { Arguments.of(status, it) }
                } + listOf(OrderStatus.CANCELLED, OrderStatus.DELETED).flatMap { status ->
                listOf(
                    OrderPaymentStatus.PAID,
                    OrderPaymentStatus.PARTIALLY_REFUNDED,
                    OrderPaymentStatus.REFUND_FAILED,
                ).map { Arguments.of(status, it) }
            }
    }
}
