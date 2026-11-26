package top.foxball.shopmall.service.payment

import com.stripe.model.Dispute
import com.stripe.model.Event
import com.stripe.model.EventDataObjectDeserializer
import com.stripe.model.Refund
import com.stripe.model.StripeObject
import com.stripe.model.checkout.Session
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderStockMovement
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.impl.OrderPaymentServiceImpl
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentQueryRequest
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentTransaction
import top.foxball.shopmall.service.payMent.stripe.StripeRefundDetails
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeService
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 保留真实订单、SKU 条件更新和外盒持久化，覆盖 clearAutomatically 后订单变成 detached 的路径。
 * Stripe 事件 claim 使用 mock：PostgreSQL 的 ON CONFLICT 幂等 SQL 不属于本 H2 回归的验证范围。
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ActiveProfiles("test")
@Import(
    OrderPaymentServiceImpl::class,
    top.foxball.shopmall.service.impl.PaymentInventoryService::class,
    DomainEventPublisher::class,
    OrderPaymentReconciliationIntegrationTest.FixedClockConfiguration::class,
)
class OrderPaymentReconciliationIntegrationTest @Autowired constructor(
    private val orderRepository: OrderRepository,
    private val itemRepository: OrderItemRepository,
    private val variantRepository: ProductVariantRepository,
    private val outboxRepository: OutboxEventRepository,
    private val entityManager: EntityManager,
    private val service: OrderPaymentServiceImpl,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @MockitoBean
    private lateinit var stripeService: StripeService

    @MockitoBean
    private lateinit var stripeDisputeService: top.foxball.shopmall.service.payMent.stripe.StripeDisputeService

    @MockitoBean
    private lateinit var carrierRegistry: top.foxball.shopmall.logistics.CarrierRegistry

    @MockitoBean
    private lateinit var coordinator: PaymentIntentCoordinator

    @MockitoBean
    private lateinit var adminAccessService: AdminAccessService

    @MockitoSpyBean
    private lateinit var webhookRepository: StripeWebhookEventRepository

    @MockitoSpyBean
    private lateinit var inventoryVariants: ProductVariantRepository

    @Test
    fun `full dispute loss and late checkout persist the closed order and release inventory once`() {
        val order = createOrder("CHARGEBACK", OrderStatus.PAID, OrderPaymentStatus.PAID)
        val variants = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)
        val intentId = requireNotNull(order.paymentIntentId)
        val resource = Dispute().apply { id = "dp_chargeback"; paymentIntent = intentId }
        val dispute = PaymentDisputeCase("dp_chargeback", "lost", order.totalAmount, "USD", "fraudulent", null)
        `when`(stripeDisputeService.retrieve("dp_chargeback", intentId)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            dispute
        }

        processWebhook(webhook("evt_chargeback_lost", "charge.dispute.closed", resource))
        processWebhook(webhook("evt_chargeback_duplicate", "charge.dispute.updated", resource))
        processWebhook(webhook("evt_paid_after_chargeback", "checkout.session.completed", checkoutSession(order)))
        service.reconcileCancellation(orderId)

        val closed = reload(orderId)
        assertEquals(OrderStatus.CANCELLED, closed.status)
        assertEquals(OrderPaymentStatus.CANCELLED, closed.paymentStatus)
        assertEquals("STRIPE_CHARGEBACK_LOST", closed.cancelReason)
        assertEquals(order.paidAt, closed.paidAt)
        assertEquals(0, closed.refundedAmount.signum())
        assertFalse(closed.paymentCancellationPending)
        assertInventory(variants, stock = 6, sales = 0)
        val audit = orderEvents(orderId).single { it.eventType == PaymentDisputeCase.EVENT_TYPE }
        val recorded = assertNotNull(PaymentDisputeCase.decodeOrNull(audit.payload))
        assertEquals(0, dispute.amount.compareTo(recorded.amount))
        assertEquals(dispute.disputeId, recorded.disputeId)
        assertEquals(dispute.providerStatus, recorded.providerStatus)
        assertEquals(dispute.currency, recorded.currency)
        assertEquals(dispute.reason, recorded.reason)
        assertEquals(dispute.respondBy, recorded.respondBy)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, audit.status)
        assertEquals(setOf("CANCELLED", PaymentDisputeCase.EVENT_TYPE), orderEvents(orderId).map { it.eventType }.toSet())
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `paid webhook persists order before SKU updates clear the persistence context`() {
        val order = createOrder("PAID", paymentIntentId = null)
        val variants = createInventory(order)
        val orderId = requireNotNull(order.id)

        processWebhook(webhook("evt_paid", "checkout.session.completed", checkoutSession(order)))
        val paid = reload(orderId)

        assertEquals(OrderStatus.PAID, paid.status)
        assertEquals(OrderPaymentStatus.PAID, paid.paymentStatus)
        assertEquals("pi_PAID", paid.paymentIntentId)
        assertEquals(clock.instant(), paid.paidAt)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(listOf("PAID"), orderEvents(orderId).map { it.eventType })

        processWebhook(webhook("evt_async_paid", "checkout.session.async_payment_succeeded", checkoutSession(order)))
        processWebhook(
            webhook("evt_expired_late", "checkout.session.expired", checkoutSession(order, "unpaid")),
        )

        assertEquals(OrderStatus.PAID, reload(orderId).status)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(1, orderEvents(orderId).size)
    }

    @Test
    fun `processing checkout persists reserved stock through expiry and releases it once on failure`() {
        val order = createOrder("PROCESSING", paymentIntentId = null)
        val variants = createInventory(order)
        val orderId = requireNotNull(order.id)

        processWebhook(
            webhook("evt_processing", "checkout.session.completed", checkoutSession(order, "unpaid")),
        )
        val processing = reload(orderId)
        assertEquals(OrderStatus.PENDING_PAYMENT, processing.status)
        assertEquals(OrderPaymentStatus.PROCESSING, processing.paymentStatus)
        assertEquals("pi_PROCESSING", processing.paymentIntentId)
        assertInventory(variants, stock = 5, sales = 0)

        processWebhook(
            webhook("evt_expired", "checkout.session.expired", checkoutSession(order, "unpaid")),
        )
        assertEquals(OrderPaymentStatus.PROCESSING, reload(orderId).paymentStatus)
        assertInventory(variants, stock = 5, sales = 0)
        assertEquals(0, orderEvents(orderId).size)

        processWebhook(
            webhook("evt_failure", "checkout.session.async_payment_failed", checkoutSession(order, "unpaid", "requires_payment_method")),
        )
        val cancelled = reload(orderId)
        assertEquals(OrderStatus.CANCELLED, cancelled.status)
        assertEquals(OrderPaymentStatus.CANCELLED, cancelled.paymentStatus)
        assertEquals("PROVIDER_PAYMENT_FAILED_OR_EXPIRED", cancelled.cancelReason)
        assertEquals(clock.instant(), cancelled.cancelledAt)
        assertFalse(cancelled.paymentCancellationPending)
        assertInventory(variants, stock = 6, sales = 0)
        assertEquals(setOf("TIMEOUT", "CANCELLED"), orderEvents(orderId).map { it.eventType }.toSet())
        assertEquals(2, orderEvents(orderId).size)

        processWebhook(
            webhook("evt_failure_replay", "checkout.session.async_payment_failed", checkoutSession(order, "unpaid", "requires_payment_method")),
        )
        assertEquals(OrderStatus.CANCELLED, reload(orderId).status)
        assertInventory(variants, stock = 6, sales = 0)
        assertEquals(2, orderEvents(orderId).size)
    }

    @Test
    fun `partial refund preceding checkout persists final state after sales update detaches the order`() {
        val order = createOrder("PARTIAL-FIRST")
        checkoutSession(order)
        val variants = createInventory(order)
        val orderId = requireNotNull(order.id)
        `when`(stripeService.listPaymentRefunds("pi_PARTIAL-FIRST")).thenReturn(
            listOf(refundDetails(order, "re_partial", PaymentRefundStatus.SUCCEEDED, "5.00")),
        )

        processWebhook(
            webhook("evt_refund_first", "refund.updated", stripeRefund(order, "re_partial", "succeeded")),
        )
        val partial = reload(orderId)

        assertEquals(OrderStatus.PAID, partial.status)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, partial.paymentStatus)
        assertEquals(BigDecimal("5.00"), partial.refundedAmount)
        assertEquals("re_partial", partial.stripeRefundId)
        assertEquals(clock.instant(), partial.paidAt)
        assertEquals(LocalDateTime.now(clock), partial.refundedAt)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(setOf("PAID", "REFUND_CONFIRMED"), orderEvents(orderId).map { it.eventType }.toSet())

        processWebhook(webhook("evt_paid_late", "checkout.session.completed", checkoutSession(order)))
        service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, reload(orderId).paymentStatus)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(2, orderEvents(orderId).size)
    }

    @Test
    fun `pending refund preceding checkout persists fulfillment block after sales update clears context`() {
        val order = createOrder("PENDING-FIRST")
        checkoutSession(order)
        val variants = createInventory(order)
        val orderId = requireNotNull(order.id)
        `when`(stripeService.listPaymentRefunds("pi_PENDING-FIRST")).thenReturn(
            listOf(refundDetails(order, "re_external", PaymentRefundStatus.PROCESSING)),
        )

        processWebhook(
            webhook("evt_refund_first", "refund.created", stripeRefund(order, "re_external", "pending")),
        )
        val refunding = reload(orderId)

        assertEquals(OrderStatus.REFUNDING, refunding.status)
        assertEquals(OrderPaymentStatus.REFUNDING, refunding.paymentStatus)
        assertEquals(OrderStatus.PAID, refunding.refundPreviousStatus)
        assertEquals(OrderPaymentStatus.PAID, refunding.refundPreviousPaymentStatus)
        assertEquals("re_external", refunding.stripeRefundId)
        assertNotNull(refunding.refundRequestedAt)
        assertInventory(variants, stock = 5, sales = 1)

        processWebhook(webhook("evt_paid_late", "checkout.session.completed", checkoutSession(order)))
        assertEquals(OrderStatus.REFUNDING, reload(orderId).status)
        `when`(stripeService.listPaymentRefunds("pi_PENDING-FIRST")).thenReturn(
            listOf(refundDetails(order, "re_external", PaymentRefundStatus.FAILED)),
        )
        processWebhook(
            webhook("evt_refund_failed", "refund.failed", stripeRefund(order, "re_external", "failed")),
        )
        val recovered = reload(orderId)

        assertEquals(OrderStatus.PAID, recovered.status)
        assertEquals(OrderPaymentStatus.PAID, recovered.paymentStatus)
        assertEquals("re_external", recovered.stripeRefundId)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(listOf("PAID"), orderEvents(orderId).map { it.eventType })
    }

    @Test
    fun `cumulative partial refunds persist terminal state and reverse inventory once across reloads`() {
        val order = createOrder("CUMULATIVE", OrderStatus.PAID, OrderPaymentStatus.PAID)
        val variants = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)
        val first = refundDetails(order, "re_one", PaymentRefundStatus.SUCCEEDED, "5.00")
        val second = refundDetails(order, "re_two", PaymentRefundStatus.SUCCEEDED, "15.00")
        `when`(stripeService.listPaymentRefunds("pi_CUMULATIVE")).thenReturn(listOf(first))

        processWebhook(webhook("evt_partial", "refund.updated", stripeRefund(order, "re_one", "succeeded")))
        val partial = reload(orderId)
        assertEquals(OrderStatus.PAID, partial.status)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, partial.paymentStatus)
        assertEquals(BigDecimal("5.00"), partial.refundedAmount)
        assertInventory(variants, stock = 5, sales = 1)

        `when`(stripeService.listPaymentRefunds("pi_CUMULATIVE")).thenReturn(listOf(second, first))
        processWebhook(webhook("evt_full", "refund.updated", stripeRefund(order, "re_two", "succeeded")))
        val refunded = reload(orderId)
        assertEquals(OrderStatus.REFUNDED, refunded.status)
        assertEquals(OrderPaymentStatus.REFUNDED, refunded.paymentStatus)
        assertEquals(BigDecimal("20.00"), refunded.refundedAmount)
        assertNotNull(refunded.refundedAt)
        assertInventory(variants, stock = 6, sales = 0)

        service.queryAdminRefundStatus(99, order.orderNo)
        reload(orderId)
        processWebhook(webhook("evt_old_partial", "refund.updated", stripeRefund(order, "re_one", "succeeded")))
        assertEquals(OrderStatus.REFUNDED, reload(orderId).status)
        assertInventory(variants, stock = 6, sales = 0)
        val events = orderEvents(orderId)
        assertEquals(1, events.count { it.eventType == "REFUNDED" })
        assertEquals(2, events.count { it.eventType == "REFUND_CONFIRMED" })
        assertEquals(3, events.size)
        assertTrue(events.all { it.aggregateId == orderId })
    }

    @Test
    fun `full refund holds remote allocations for review and returns unallocated stock once`() {
        val order = createOrder("REMOTE", OrderStatus.PAID, OrderPaymentStatus.PAID)
        val (allocatedVariant, unallocatedVariant) = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)
        val shipmentId = requireNotNull(transactions.execute {
            val item = itemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).first()
            val shipment = Shipment(
                shipmentNo = "SHIP-REMOTE-$orderId", orderId = orderId, carrierCode = CarrierCode.FOUR_PX,
                status = ShipmentStatus.LABEL_CREATED, trackingNo = "REMOTE-$orderId",
                shippingAddress = order.shippingAddress, createdBy = 99,
            )
            entityManager.persist(shipment)
            entityManager.persist(ShipmentItem(shipment = shipment, orderItemId = requireNotNull(item.id), quantity = 1))
            entityManager.flush()
            requireNotNull(shipment.id)
        })
        `when`(stripeService.listPaymentRefunds("pi_REMOTE")).thenReturn(
            listOf(refundDetails(order, "re_remote", PaymentRefundStatus.SUCCEEDED)),
        )

        processWebhook(webhook("evt_remote_refunded", "refund.updated", stripeRefund(order, "re_remote", "succeeded")))
        processWebhook(webhook("evt_remote_replayed", "refund.updated", stripeRefund(order, "re_remote", "succeeded")))

        assertEquals(OrderStatus.REFUNDED, reload(orderId).status)
        assertEquals(ShipmentStatus.CANCEL_PENDING, transactions.execute {
            entityManager.find(Shipment::class.java, shipmentId).status
        })
        assertInventory(listOf(allocatedVariant), stock = 5, sales = 0)
        assertInventory(listOf(unallocatedVariant), stock = 6, sales = 0)
        val review = orderEvents(orderId).single { it.eventType == PaymentInventoryReview.EVENT_TYPE }
        assertEquals(PaymentInventoryReview.CARRIER_CUSTODY_ERROR, review.lastErrorCode)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, review.status)
        val pending = requireNotNull(PaymentInventoryReview.decodeOrNull(review.payload, orderId))
        assertEquals(PaymentInventoryOperation.RESTOCK, pending.operation)
        assertEquals(allocatedVariant, pending.variantId)
        assertEquals(1, pending.quantity)
        assertEquals(0, outboxRepository
            .findAllByAggregateTypeAndAggregateIdAndEventType(OrderStockMovement.AGGREGATE_TYPE, allocatedVariant, OrderStockMovement.EVENT_TYPE).size)
        assertEquals(1, outboxRepository
            .findAllByAggregateTypeAndAggregateIdAndEventType(OrderStockMovement.AGGREGATE_TYPE, unallocatedVariant, OrderStockMovement.EVENT_TYPE).size)
    }

    @Test
    fun `fulfilled refund persists terminal state without restocking shipped inventory`() {
        val order = createOrder("SHIPPED", OrderStatus.REFUNDING, OrderPaymentStatus.REFUNDING).apply {
            refundPreviousStatus = OrderStatus.SHIPPED
            refundPreviousPaymentStatus = OrderPaymentStatus.PAID
            refundAttemptKey = "attempt-shipped-uuid"
            stripeRefundId = "re_shipped"
            shippedAt = clock.instant().minusSeconds(60)
        }
        orderRepository.saveAndFlush(order)
        val variants = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)
        `when`(stripeService.listPaymentRefunds("pi_SHIPPED")).thenReturn(
            listOf(refundDetails(order, "re_shipped", PaymentRefundStatus.SUCCEEDED, attemptKey = order.refundAttemptKey)),
        )

        service.queryAdminRefundStatus(99, order.orderNo)
        val refunded = reload(orderId)

        assertEquals(OrderStatus.REFUNDED, refunded.status)
        assertEquals(OrderPaymentStatus.REFUNDED, refunded.paymentStatus)
        assertEquals(clock.instant().minusSeconds(60), refunded.shippedAt)
        assertInventory(variants, stock = 5, sales = 0)
        service.queryAdminRefundStatus(99, order.orderNo)
        reload(orderId)
        assertInventory(variants, stock = 5, sales = 0)
        assertEquals(2, orderEvents(orderId).size)
    }

    @Test
    fun `deleted late payment persists compensation and completes refund without returning stock again`() {
        val order = createOrder("DELETED", OrderStatus.DELETED, OrderPaymentStatus.CANCELLED, paymentIntentId = null).apply {
            deletedPreviousStatus = OrderStatus.CANCELLED
        }
        orderRepository.saveAndFlush(order)
        val variants = createInventory(order)
        val orderId = requireNotNull(order.id)

        processWebhook(webhook("evt_deleted_paid", "checkout.session.async_payment_succeeded", checkoutSession(order)))
        val refunding = reload(orderId)
        val attemptKey = assertNotNull(refunding.refundAttemptKey)

        assertEquals(OrderStatus.DELETED, refunding.status)
        assertEquals(OrderPaymentStatus.REFUNDING, refunding.paymentStatus)
        assertEquals("pi_DELETED", refunding.paymentIntentId)
        assertTrue(refunding.paymentCancellationPending)
        assertEquals(listOf("PAYMENT_CONFLICT_REFUND"), orderEvents(orderId).map { it.eventType })
        assertInventory(variants, stock = 5, sales = 0)

        `when`(stripeService.listPaymentRefunds("pi_DELETED")).thenReturn(
            emptyList(),
            listOf(refundDetails(refunding, "re_deleted", PaymentRefundStatus.SUCCEEDED, attemptKey = attemptKey)),
        )
        `when`(coordinator.refund("pi_DELETED", attemptKey)).thenReturn(stripeRefund(refunding, "re_deleted", "succeeded"))
        service.reconcileConflictRefund(orderId)
        val refunded = reload(orderId)
        processWebhook(webhook("evt_deleted_replay", "checkout.session.completed", checkoutSession(order)))

        assertEquals(OrderStatus.DELETED, refunded.status)
        assertEquals(OrderPaymentStatus.REFUNDED, refunded.paymentStatus)
        assertEquals(BigDecimal("20.00"), refunded.refundedAmount)
        assertFalse(refunded.paymentCancellationPending)
        assertEquals(OrderPaymentStatus.REFUNDED, reload(orderId).paymentStatus)
        assertInventory(variants, stock = 5, sales = 0)
        verify(coordinator).refund("pi_DELETED", attemptKey)
        assertEquals(setOf("PAYMENT_CONFLICT_REFUND", "REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED"),
            orderEvents(orderId).map { it.eventType }.toSet())
        assertEquals(3, orderEvents(orderId).size)
    }

    @Test
    fun `deleted completed paid order retains payment and inventory after duplicate success callbacks`() {
        val order = createOrder("DELETED-COMPLETED", OrderStatus.DELETED, OrderPaymentStatus.PAID).apply {
            deletedPreviousStatus = OrderStatus.COMPLETED
            shippedAt = clock.instant().minusSeconds(120)
            deliveredAt = clock.instant().minusSeconds(60)
        }
        orderRepository.saveAndFlush(order)
        val variants = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)

        processWebhook(webhook("evt_completed_replay", "checkout.session.completed", checkoutSession(order)))
        reload(orderId)
        processWebhook(
            webhook("evt_async_replay", "checkout.session.async_payment_succeeded", checkoutSession(order)),
        )
        val deleted = reload(orderId)

        assertEquals(OrderStatus.DELETED, deleted.status)
        assertEquals(OrderStatus.COMPLETED, deleted.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.PAID, deleted.paymentStatus)
        assertFalse(deleted.paymentCancellationPending)
        assertEquals(null, deleted.refundAttemptKey)
        assertEquals(null, deleted.stripeRefundId)
        assertEquals(null, deleted.refundRequestedAt)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(0, orderEvents(orderId).size)
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `failed refund restores completed order and retains attempt history in database`() {
        val order = createOrder("COMPLETED", OrderStatus.REFUNDING, OrderPaymentStatus.REFUNDING).apply {
            refundPreviousStatus = OrderStatus.COMPLETED
            refundPreviousPaymentStatus = OrderPaymentStatus.PAID
            refundAttemptKey = "attempt-completed-uuid"
            stripeRefundId = "re_failed"
            shippedAt = clock.instant().minusSeconds(120)
            deliveredAt = clock.instant().minusSeconds(60)
        }
        orderRepository.saveAndFlush(order)
        val variants = createInventory(order, sales = 1)
        val orderId = requireNotNull(order.id)
        `when`(stripeService.listPaymentRefunds("pi_COMPLETED")).thenReturn(
            listOf(refundDetails(order, "re_failed", PaymentRefundStatus.FAILED, attemptKey = order.refundAttemptKey)),
        )

        service.queryAdminRefundStatus(99, order.orderNo)
        val recovered = reload(orderId)

        assertEquals(OrderStatus.COMPLETED, recovered.status)
        assertEquals(OrderPaymentStatus.PAID, recovered.paymentStatus)
        assertEquals("attempt-completed-uuid", recovered.refundAttemptKey)
        assertEquals("re_failed", recovered.stripeRefundId)
        assertEquals(clock.instant().minusSeconds(60), recovered.deliveredAt)
        assertInventory(variants, stock = 5, sales = 1)
        assertEquals(0, orderEvents(orderId).size)
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `successful refund commits and reports missing SKU inventory once`() {
        val order = createOrder("MISSING-SKU-REFUND", OrderStatus.REFUNDING, OrderPaymentStatus.REFUNDING).apply {
            refundPreviousStatus = OrderStatus.PAID
            stripeRefundId = "re_missing_sku"
        }
        orderRepository.saveAndFlush(order)
        val orderId = requireNotNull(order.id)
        val variantIds = createInventory(order, sales = 1)
        variantRepository.deleteById(variantIds.first())
        val refund = refundDetails(order, "re_missing_sku", PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds("pi_MISSING-SKU-REFUND")).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            listOf(refund)
        }

        repeat(2) { service.queryAdminRefundStatus(99, order.orderNo) }

        val persisted = reload(orderId)
        assertEquals(OrderStatus.REFUNDED, persisted.status)
        assertEquals(OrderPaymentStatus.REFUNDED, persisted.paymentStatus)
        assertEquals(order.totalAmount, persisted.refundedAmount)
        assertEquals(refund.refund.providerRefundId, persisted.stripeRefundId)
        assertInventory(variantIds.drop(1), stock = 6, sales = 0)
        val events = orderEvents(orderId)
        assertEquals(mapOf("PAYMENT_INVENTORY_REVIEW" to 2, "REFUNDED" to 1, "REFUND_CONFIRMED" to 1),
            events.groupingBy { it.eventType }.eachCount())
        val inventoryReviews = events.filter { it.eventType == "PAYMENT_INVENTORY_REVIEW" }.map { it.payload }
        assertTrue(inventoryReviews.all { it.contains("\"variantId\":${variantIds.first()}") })
        assertTrue(inventoryReviews.any { it.contains("\"operation\":\"RESTOCK\"") })
        assertTrue(inventoryReviews.any { it.contains("\"operation\":\"DECREMENT_SALES\"") })
    }

    @Test
    fun `paid webhook commits and reports missing SKU inventory once`() {
        val order = createOrder("MISSING-SKU-PAID", paymentIntentId = null)
        val orderId = requireNotNull(order.id)
        val variantIds = createInventory(order)
        variantRepository.deleteById(variantIds.first())
        val event = webhook("evt_missing_sku", "checkout.session.completed", checkoutSession(order))

        service.handleWebhookEvent(event)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, reload(orderId).paymentStatus)
        assertEquals(listOf("STRIPE_WEBHOOK"), outboxRepository.findAll()
            .filter { it.payload.contains(event.id) }.map { it.eventType })
        service.processWebhookEvent(event.id)
        service.processWebhookEvent(event.id)

        val persisted = reload(orderId)
        assertEquals(OrderStatus.PAID, persisted.status)
        assertEquals(OrderPaymentStatus.PAID, persisted.paymentStatus)
        assertEquals("pi_MISSING-SKU-PAID", persisted.paymentIntentId)
        assertEquals(clock.instant(), persisted.paidAt)
        assertInventory(variantIds.drop(1), stock = 5, sales = 1)
        assertNotNull(webhookRepository.findById(event.id).orElseThrow().processedAt)
        val events = orderEvents(orderId)
        assertEquals(mapOf("PAYMENT_INVENTORY_REVIEW" to 1, "PAID" to 1),
            events.groupingBy { it.eventType }.eachCount())
        val inventoryReview = events.single { it.eventType == "PAYMENT_INVENTORY_REVIEW" }.payload
        assertTrue(inventoryReview.contains("\"variantId\":${variantIds.first()}"))
        assertTrue(inventoryReview.contains("\"operation\":\"INCREMENT_SALES\""))
    }

    @Test
    fun `deleted fulfilled partial then full refund reverses sales once across callbacks and reversal`() {
        for (previous in listOf(OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
            val order = createOrder("DELETED-REFUND-$previous", OrderStatus.DELETED, OrderPaymentStatus.PAID).apply {
                deletedPreviousStatus = previous
                // 老订单仅保留删除前履约状态，不能因缺少运单和时间戳回补库存。
            }.let(orderRepository::saveAndFlush)
            val orderId = requireNotNull(order.id)
            val variants = createInventory(order, sales = 3)
            val first = refundDetails(order, "re_deleted_first_$previous", PaymentRefundStatus.SUCCEEDED, "5.00")
            val second = refundDetails(order, "re_deleted_second_$previous", PaymentRefundStatus.SUCCEEDED, "15.00")
            `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(first))

            processWebhook(webhook("evt_deleted_partial_$previous", "refund.updated", stripeRefund(order, first.refund.providerRefundId, "succeeded")))
            assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, reload(orderId).paymentStatus)
            assertFalse(reload(orderId).refundInventoryApplied)
            assertInventory(variants, stock = 5, sales = 3)

            `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(second, first))
            repeat(2) { service.queryAdminRefundStatus(99, order.orderNo) }
            processWebhook(webhook("evt_deleted_refund_$previous", "refund.updated", stripeRefund(order, second.refund.providerRefundId, "succeeded")))
            assertEquals(OrderStatus.DELETED, reload(orderId).status)
            assertEquals(previous, reload(orderId).deletedPreviousStatus)
            assertEquals(OrderPaymentStatus.REFUNDED, reload(orderId).paymentStatus)
            assertTrue(reload(orderId).refundInventoryApplied)
            assertInventory(variants, stock = 5, sales = 2)

            val reversed = refundDetails(order, second.refund.providerRefundId, PaymentRefundStatus.FAILED, "15.00")
            `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(first, reversed))
            service.queryAdminRefundStatus(99, order.orderNo)
            assertEquals(OrderPaymentStatus.REFUND_FAILED, reload(orderId).paymentStatus)
            val replacement = refundDetails(order, "re_deleted_replacement_$previous", PaymentRefundStatus.SUCCEEDED, "15.00")
            `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(first, reversed, replacement))
            repeat(2) { service.queryAdminRefundStatus(99, order.orderNo) }
            assertInventory(variants, stock = 5, sales = 2)
            assertEquals(previous, reload(orderId).deletedPreviousStatus)
            assertEquals(1, orderEvents(orderId).count { it.eventType == "REFUNDED" })
        }
    }

    @Test
    fun `deleted cancelled and already refunded orders do not alter other sales on refund reconciliation`() {
        for (previous in listOf(OrderStatus.CANCELLED, OrderStatus.REFUNDED)) {
            val order = createOrder("DEL-SETTLED-$previous", OrderStatus.DELETED, OrderPaymentStatus.REFUNDING).apply {
                deletedPreviousStatus = previous
                refundPreviousStatus = OrderStatus.DELETED
                refundAttemptKey = "deleted-settled-$previous"
            }.let(orderRepository::saveAndFlush)
            val variants = createInventory(order, sales = 3)
            `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(
                listOf(refundDetails(order, "re_deleted_settled_$previous", PaymentRefundStatus.SUCCEEDED)),
            )

            repeat(2) { service.queryAdminRefundStatus(99, order.orderNo) }

            assertEquals(OrderStatus.DELETED, reload(requireNotNull(order.id)).status)
            assertEquals(previous, reload(requireNotNull(order.id)).deletedPreviousStatus)
            assertEquals(OrderPaymentStatus.REFUNDED, reload(requireNotNull(order.id)).paymentStatus)
            assertInventory(variants, stock = 5, sales = 3)
            assertTrue(orderEvents(requireNotNull(order.id)).none { it.eventType == "REFUNDED" })
        }
    }

    @Test
    fun `deleted refund inventory failure rolls back financial state marker and earlier sku changes`() {
        val order = createOrder("DELETED-REFUND-ROLLBACK", OrderStatus.DELETED, OrderPaymentStatus.REFUNDING).apply {
            deletedPreviousStatus = OrderStatus.COMPLETED
            refundPreviousStatus = OrderStatus.DELETED
            refundAttemptKey = "deleted-refund-rollback"
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variants = createInventory(order, sales = 3)
        `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(
            listOf(refundDetails(order, "re_deleted_rollback", PaymentRefundStatus.SUCCEEDED)),
        )
        doAnswer {
            // 第一条 SKU 已通过真实仓储执行并 flush；第二条注入失败验证整个事务回滚。
            assertEquals(2L, variantRepository.findById(variants.first()).orElseThrow().salesVolume)
            throw IllegalStateException("review fixture: second inventory update failed")
        }.`when`(inventoryVariants).decrementSales(variants.last(), 1)

        assertFailsWith<IllegalStateException> { service.queryAdminRefundStatus(99, order.orderNo) }

        val unchanged = reload(orderId)
        assertEquals(OrderStatus.DELETED, unchanged.status)
        assertEquals(OrderStatus.COMPLETED, unchanged.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.REFUNDING, unchanged.paymentStatus)
        assertFalse(unchanged.refundInventoryApplied)
        assertEquals(BigDecimal("0.00"), unchanged.refundedAmount)
        assertInventory(variants, stock = 5, sales = 3)
        assertTrue(orderEvents(orderId).isEmpty())
    }

    private fun createOrder(
        suffix: String,
        status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PENDING_PAYMENT,
        paymentIntentId: String? = "pi_$suffix",
    ): OrderEntity = orderRepository.saveAndFlush(
        OrderEntity(
            orderNo = "PAYMENT-$suffix",
            customerId = 7001,
            status = status,
            paymentStatus = paymentStatus,
            stripeCheckoutSessionId = "cs_$suffix",
            paymentIntentId = paymentIntentId,
            itemsSubtotal = BigDecimal("20.00"),
            totalAmount = BigDecimal("20.00"),
            paidAt = if (paymentStatus in setOf(OrderPaymentStatus.PAID, OrderPaymentStatus.REFUNDING)) {
                clock.instant().minusSeconds(300)
            } else null,
            shippingAddress = OrderShippingAddress(
                name = "Payment Test",
                phone = "+12025550123",
                country = "US",
                city = "Austin",
                address1 = "1 Main St",
            ),
        ),
    )

    private fun createInventory(order: OrderEntity, sales: Int = 0): List<Long> = requireNotNull(transactions.execute {
        val productType = ProductType(code = "PAYMENT_${order.id}", name = "Payment test")
        entityManager.persist(productType)
        val product = Product(productType = productType, name = "Payment product")
        val variants = listOf("Black", "White").map { color ->
            ProductVariant(
                sku = "PAYMENT-${order.id}-$color",
                color = color,
                price = BigDecimal("10.00"),
                warehouseVolume = 5,
                salesVolume = sales.toLong(),
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "color=$color",
            ).also(product::addVariant)
        }
        entityManager.persist(product)
        entityManager.flush()
        variants.forEach { variant ->
            itemRepository.saveAndFlush(
                OrderItem(
                    order = order,
                    productId = requireNotNull(product.id),
                    variantId = requireNotNull(variant.id),
                    sku = variant.sku,
                    productSnapshot = "{}",
                    unitPrice = BigDecimal("10.00"),
                    quantity = 1,
                    lineTotal = BigDecimal("10.00"),
                ),
            )
        }
        variants.map { requireNotNull(it.id) }
    })

    private fun reload(orderId: Long): OrderEntity = orderRepository.findById(orderId).orElseThrow()

    private fun orderEvents(orderId: Long) = outboxRepository.findAll()
        .filter { it.aggregateType == "ORDER" && it.aggregateId == orderId }

    private fun assertInventory(variantIds: List<Long>, stock: Int, sales: Int) {
        variantIds.forEach { variantId ->
            val variant = variantRepository.findById(variantId).orElseThrow()
            assertEquals(stock, variant.warehouseVolume, "SKU $variantId stock")
            assertEquals(sales.toLong(), variant.salesVolume, "SKU $variantId sales")
        }
    }

    private fun checkoutSession(
        order: OrderEntity,
        paymentStatus: String = "paid",
        intentStatus: String = if (paymentStatus == "paid") "succeeded" else "processing",
    ): Session {
        val sessionId = requireNotNull(order.stripeCheckoutSessionId)
        val intentId = order.paymentIntentId ?: sessionId.replaceFirst("cs_", "pi_")
        val amount = PaymentAmount(order.totalAmount, order.currency)
        val status = when (intentStatus) {
            "succeeded" -> PaymentStatus.SUCCEEDED
            "processing" -> PaymentStatus.PROCESSING
            else -> PaymentStatus.PENDING
        }
        `when`(stripeService.retrieveCheckoutSession(sessionId)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            StripeCheckoutSession(sessionId, intentId, null, "complete", null, paymentStatus, amount, status)
        }
        `when`(stripeService.queryPayment(PaymentQueryRequest(intentId))).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            PaymentTransaction(providerPaymentId = intentId, amount = amount, status = status, rawStatus = intentStatus,
                amountReceived = amount.takeIf { status == PaymentStatus.SUCCEEDED })
        }
        return Session().apply {
            id = sessionId
            paymentIntent = intentId
            this.paymentStatus = paymentStatus
        }
    }

    private fun stripeRefund(order: OrderEntity, id: String, status: String): Refund = Refund().also {
        it.id = id
        it.paymentIntent = requireNotNull(order.paymentIntentId)
        it.status = status
        it.amount = 2000L
        it.currency = "usd"
    }

    private fun refundDetails(
        order: OrderEntity,
        id: String,
        status: PaymentRefundStatus,
        amount: String = "20.00",
        attemptKey: String? = null,
    ) = StripeRefundDetails(
        PaymentRefund(
            providerRefundId = id,
            providerPaymentId = requireNotNull(order.paymentIntentId),
            amount = PaymentAmount(BigDecimal(amount), "USD"),
            status = status,
        ),
        attemptKey,
    )

    private fun webhook(id: String, type: String, eventObject: StripeObject): Event {
        val uniqueId = "$id-" + UUID.randomUUID()
        val deserializer = mock(EventDataObjectDeserializer::class.java)
        `when`(deserializer.getObject()).thenReturn(Optional.of(eventObject))
        doAnswer {
            entityManager.persist(StripeWebhookEvent(eventId = uniqueId, eventType = type, receivedAt = clock.instant()))
            1
        }.`when`(webhookRepository).claim(uniqueId, type)
        return mock(Event::class.java).also {
            `when`(it.id).thenReturn(uniqueId)
            `when`(it.type).thenReturn(type)
            `when`(it.dataObjectDeserializer).thenReturn(deserializer)
        }
    }

    private fun processWebhook(event: Event) {
        service.handleWebhookEvent(event)
        service.processWebhookEvent(event.id)
        assertNotNull(webhookRepository.findById(event.id).orElseThrow().processedAt)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class FixedClockConfiguration {
        @Bean
        @Primary
        fun paymentTestClock(): Clock = Clock.fixed(Instant.parse("2026-07-28T08:00:00Z"), ZoneOffset.UTC)
    }
}
