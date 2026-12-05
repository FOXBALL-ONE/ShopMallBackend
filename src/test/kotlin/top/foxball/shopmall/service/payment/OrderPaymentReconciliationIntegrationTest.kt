package top.foxball.shopmall.service.payment

import com.stripe.model.Dispute
import com.stripe.model.Event
import com.stripe.model.EventDataObjectDeserializer
import com.stripe.model.Refund
import com.stripe.model.StripeObject
import com.stripe.model.checkout.Session
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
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
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.entity.jdbc.AllocationStatus
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.NormalizedTrackingStatus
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
import top.foxball.shopmall.entity.jdbc.ShipmentTrack
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.entity.jdbc.TrackSource
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.logistics.CancelLabelRequest
import top.foxball.shopmall.logistics.CancelLabelResult
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierCapabilities
import top.foxball.shopmall.logistics.TrackingEvent
import top.foxball.shopmall.repository.FulfillmentQueryRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentTrackRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderStockMovement
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.PaymentSettlementEvidence
import top.foxball.shopmall.service.SettlementService
import top.foxball.shopmall.service.ShipmentService
import top.foxball.shopmall.service.impl.OrderPaymentServiceImpl
import top.foxball.shopmall.service.impl.ShipmentOutboxProcessor
import top.foxball.shopmall.service.impl.ShipmentServiceImpl
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderError
import top.foxball.shopmall.service.payMent.PaymentProviderException
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentQueryRequest
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentTransaction
import top.foxball.shopmall.service.payMent.stripe.StripeRefundDetails
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeService
import top.foxball.shopmall.shared.LogisticsIdempotencyService
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import top.foxball.shopmall.shared.ShipmentNoGenerator
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    ShipmentOutboxProcessor::class,
    ShipmentServiceImpl::class,
    FulfillmentQueryRepository::class,
    LogisticsIdempotencyService::class,
    LogisticsProperties::class,
    ShipmentNoGenerator::class,
    top.foxball.shopmall.service.impl.PaymentInventoryService::class,
    DomainEventPublisher::class,
    SettlementService::class,
    OrderPaymentReconciliationIntegrationTest.FixedClockConfiguration::class,
)
class OrderPaymentReconciliationIntegrationTest @Autowired constructor(
    private val orderRepository: OrderRepository,
    private val itemRepository: OrderItemRepository,
    private val variantRepository: ProductVariantRepository,
    private val outboxRepository: OutboxEventRepository,
    private val entityManager: EntityManager,
    private val service: OrderPaymentServiceImpl,
    private val shipmentOutbox: ShipmentOutboxProcessor,
    private val shipments: ShipmentService,
    private val shipmentItems: ShipmentItemRepository,
    private val clock: Clock,
    private val settlement: SettlementService,
    private val jdbc: JdbcTemplate,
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

    @MockitoSpyBean
    private lateinit var shipmentTracks: ShipmentTrackRepository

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

    @ParameterizedTest
    @CsvSource(
        "false,COMPLETED,true",
        "true,COMPLETED,true",
        "true,COMPLETED,false",
        "true,DELIVERED,false",
        "true,SHIPPED,false",
    )
    fun `fulfilled dispute reverses sales once and preserves shipped stock`(
        archived: Boolean,
        fulfilledStatus: OrderStatus,
        hasTimestamps: Boolean,
    ) {
        val suffix = "DP-$archived-$fulfilledStatus-$hasTimestamps"
        val order = createOrder(suffix, fulfilledStatus, OrderPaymentStatus.PAID).apply {
            if (hasTimestamps) {
                shippedAt = clock.instant().minusSeconds(240)
                deliveredAt = clock.instant().minusSeconds(120)
            } else {
                paidAt = null
            }
            if (archived) {
                deletedPreviousStatus = fulfilledStatus
                status = OrderStatus.DELETED
            }
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variants = createInventory(order, sales = 3)
        val intentId = requireNotNull(order.paymentIntentId)
        val disputeId = "dp_$suffix"
        val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
        val dispute = PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null)
        `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(dispute)

        val firstEvent = webhook("evt_$suffix", "charge.dispute.closed", resource)
        processWebhook(firstEvent)
        assertInventory(variants, stock = 5, sales = 2)
        service.processWebhookEvent(firstEvent.id)
        processWebhook(webhook("evt_repeat_$suffix", "charge.dispute.updated", resource))

        val closed = reload(orderId)
        assertEquals(OrderPaymentStatus.CANCELLED, closed.paymentStatus)
        assertEquals("STRIPE_CHARGEBACK_LOST", closed.cancelReason)
        assertEquals(if (archived) OrderStatus.DELETED else OrderStatus.CANCELLED, closed.status)
        assertEquals(fulfilledStatus.takeIf { archived }, closed.deletedPreviousStatus)
        assertEquals(
            if (archived && fulfilledStatus != OrderStatus.SHIPPED) fulfilledStatus else closed.status,
            closed.customerFacingStatus,
        )
        assertInventory(variants, stock = 5, sales = 2)
        val events = orderEvents(orderId)
        val audit = events.single { it.eventType == PaymentDisputeCase.EVENT_TYPE }
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, audit.status)
        assertEquals(0, requireNotNull(PaymentDisputeCase.decodeOrNull(audit.payload)).amount.compareTo(dispute.amount))
        assertEquals(if (archived) 0 else 1, events.count { it.eventType == "CANCELLED" })
    }

    @ParameterizedTest
    @CsvSource("true,false", "false,false", "true,true")
    fun `legacy partially shipped archives settle undispatched lines once and preserve shipped stock`(
        hasDispatchedItems: Boolean,
        remotePendingLabel: Boolean,
    ) {
        val suffix = "SPLIT-$hasDispatchedItems-$remotePendingLabel"
        val order = createOrder(suffix, OrderStatus.DELETED, OrderPaymentStatus.PAID).apply {
            deletedPreviousStatus = OrderStatus.SHIPPED
            paidAt = null
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val (shippedVariant, pendingVariant) = createInventory(order, sales = 2)
        val (shippedId, pendingId) = requireNotNull(transactions.execute {
            val (shipped, pending) = itemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId)
            val dispatched = Shipment(
                shipmentNo = "DISPATCHED-$orderId", orderId = orderId, carrierCode = CarrierCode.MANUAL,
                status = ShipmentStatus.IN_TRANSIT, shippingAddress = order.shippingAddress, createdBy = 99,
            )
            val pendingShipment = Shipment(
                shipmentNo = "PENDING-$orderId", orderId = orderId,
                carrierCode = if (remotePendingLabel) CarrierCode.FOUR_PX else CarrierCode.MANUAL,
                trackingNo = "TRACK-PENDING-$orderId",
                status = ShipmentStatus.LABEL_CREATED, shippingAddress = order.shippingAddress, createdBy = 99,
            )
            entityManager.persist(dispatched)
            entityManager.persist(pendingShipment)
            if (hasDispatchedItems) {
                entityManager.persist(ShipmentItem(shipment = dispatched, orderItemId = requireNotNull(shipped.id), quantity = 1))
            }
            entityManager.persist(ShipmentItem(shipment = pendingShipment, orderItemId = requireNotNull(pending.id), quantity = 1))
            requireNotNull(dispatched.id) to requireNotNull(pendingShipment.id)
        })
        val intentId = requireNotNull(order.paymentIntentId)
        val disputeId = "dp_$suffix"
        val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
        `when`(stripeDisputeService.retrieve(disputeId, intentId))
            .thenReturn(PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null))

        val firstEvent = webhook("evt_$suffix", "charge.dispute.closed", resource)
        processWebhook(firstEvent)
        service.processWebhookEvent(firstEvent.id)
        processWebhook(webhook("evt_repeat_$suffix", "charge.dispute.updated", resource))

        val settled = reload(orderId)
        assertEquals(OrderStatus.DELETED, settled.status)
        assertEquals(OrderStatus.SHIPPED, settled.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.CANCELLED, settled.paymentStatus)
        assertEquals("STRIPE_CHARGEBACK_LOST", settled.cancelReason)
        assertInventory(listOf(shippedVariant), stock = 5, sales = 1)
        val expectedStock = if (hasDispatchedItems && !remotePendingLabel) 6 else 5
        assertInventory(listOf(pendingVariant), stock = expectedStock, sales = 1)
        transactions.executeWithoutResult {
            assertEquals(ShipmentStatus.IN_TRANSIT, entityManager.find(Shipment::class.java, shippedId).status)
            val pending = entityManager.find(Shipment::class.java, pendingId)
            assertEquals("STRIPE_CHARGEBACK_LOST", pending.cancelReason)
            assertEquals(if (remotePendingLabel) ShipmentStatus.CANCEL_PENDING else ShipmentStatus.CANCELLED, pending.status)
        }
        val pendingAllocation = shipmentItems.findAllByShipment_IdOrderById(pendingId).single()
        assertEquals(if (remotePendingLabel) AllocationStatus.ALLOCATED else AllocationStatus.RELEASED, pendingAllocation.allocationStatus)
        val shipmentEvent = if (remotePendingLabel) "SHIPMENT_CANCEL_REQUESTED" else "SHIPMENT_CANCELLED"
        assertEquals(1, outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("SHIPMENT", pendingId, shipmentEvent).size)
        val events = orderEvents(orderId)
        assertEquals(1, events.count { it.eventType == PaymentDisputeCase.EVENT_TYPE })
        assertFalse(events.any { it.eventType == "CANCELLED" })
        val reviews = events.filter { it.eventType == PaymentInventoryReview.EVENT_TYPE }
        if (remotePendingLabel) {
            val review = reviews.single()
            assertEquals(PaymentInventoryReview.CARRIER_CUSTODY_ERROR, review.lastErrorCode)
            assertEquals(pendingVariant, PaymentInventoryReview.decodeOrNull(review.payload, orderId)?.variantId)
        } else {
            assertTrue(reviews.isEmpty())
        }
    }

    @ParameterizedTest
    @CsvSource(
        "CANCELLED,LEGACY,PAID,false",
        "DELETED,CANCELLED,PAID,false",
        "DELETED,LEGACY,PAID,false",
        "DELETED,REFUNDED,REFUNDED,false",
        "DELETED,COMPLETED,REFUND_FAILED,true",
        nullValues = ["LEGACY"],
    )
    fun `dispute preserves stock and other sales for previously cancelled or refunded orders`(
        orderStatus: OrderStatus,
        archivedStatus: OrderStatus?,
        paymentState: OrderPaymentStatus,
        refundInventoryApplied: Boolean,
    ) {
        val suffix = "DP-$orderStatus-$archivedStatus"
        val order = createOrder(suffix, orderStatus, OrderPaymentStatus.PAID).apply {
            deletedPreviousStatus = archivedStatus
            paymentStatus = paymentState
            this.refundInventoryApplied = refundInventoryApplied
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variants = createInventory(order, sales = 3)
        val intentId = requireNotNull(order.paymentIntentId)
        val disputeId = "dp_$suffix"
        val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
        `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(
            PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null),
        )

        processWebhook(webhook("evt_$suffix", "charge.dispute.closed", resource))

        val settled = reload(orderId)
        assertEquals(orderStatus, settled.status)
        assertEquals(archivedStatus, settled.deletedPreviousStatus)
        assertEquals(
            if (paymentState == OrderPaymentStatus.REFUNDED) paymentState else OrderPaymentStatus.CANCELLED,
            settled.paymentStatus,
        )
        assertInventory(variants, stock = 5, sales = 3)
        assertEquals(listOf(PaymentDisputeCase.EVENT_TYPE), orderEvents(orderId).map { it.eventType })
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `dispute settlement after a full refund reversal preserves fulfillment and inventory`(archived: Boolean) {
        val suffix = "REFUND-LOSS-$archived"
        val order = createOrder(suffix, OrderStatus.PAID, OrderPaymentStatus.PAID)
        val orderId = requireNotNull(order.id)
        val intentId = requireNotNull(order.paymentIntentId)
        val variants = createInventory(order, sales = 1)
        val refund = refundDetails(order, "re_loss_$archived", PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(refund))
        service.reconcilePayment(orderId)
        assertTrue(reload(orderId).refundInventoryApplied)
        assertInventory(variants, stock = 6, sales = 0)
        if (archived) {
            transactions.executeWithoutResult {
                requireNotNull(orderRepository.lockById(orderId)).apply {
                    status = OrderStatus.DELETED
                    deletedPreviousStatus = OrderStatus.REFUNDED
                }
            }
        }
        val reversed = refundDetails(order, refund.refund.providerRefundId, PaymentRefundStatus.FAILED)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(reversed))
        service.reconcilePayment(orderId)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, reload(orderId).paymentStatus)

        val disputeId = "dp_loss_$archived"
        val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
        val loss = PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null)
        `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(loss)
        processWebhook(webhook("evt_loss_$archived", "charge.dispute.closed", resource))
        processWebhook(webhook("evt_repeat_loss_$archived", "charge.dispute.updated", resource))
        val settled = reload(orderId)
        assertEquals(if (archived) OrderStatus.DELETED else OrderStatus.REFUNDED, settled.status)
        assertEquals(OrderStatus.REFUNDED.takeIf { archived }, settled.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.CANCELLED, settled.paymentStatus)
        assertEquals("STRIPE_CHARGEBACK_LOST", settled.cancelReason)
        assertFalse(settled.paymentCancellationPending)
        assertTrue(settled.refundInventoryApplied)
        assertEquals(0, service.queryAdminRefundStatus(99, order.orderNo).remainingRefundableAmount.signum())
        service.reconcileRequestedRefund(orderId)
        service.reconcileConflictRefund(orderId)
        verifyNoInteractions(coordinator)

        `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(loss.copy(providerStatus = "won"))
        processWebhook(webhook("evt_win_$archived", "charge.dispute.updated", resource))

        val events = orderEvents(orderId)
        val review = events.single { it.eventType == PaymentDisputeCase.EVENT_TYPE }
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, review.status)
        assertEquals("STRIPE_CHARGEBACK_LATE_WIN_REVIEW_REQUIRED", review.lastErrorCode)
        assertEquals(OrderPaymentStatus.CANCELLED, reload(orderId).paymentStatus)
        assertInventory(variants, stock = 6, sales = 0)
        assertEquals(1, events.count { it.eventType == "REFUNDED" })
        assertTrue(events.none { it.eventType == "CANCELLED" })
    }

    @Test
    fun `failed archived dispute sales update rolls back the loss marker and preceding sku update`() {
        val order = createOrder("DISPUTE-ROLLBACK", OrderStatus.DELETED, OrderPaymentStatus.PAID).apply {
            deletedPreviousStatus = OrderStatus.COMPLETED
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variants = createInventory(order, sales = 3)
        val intentId = requireNotNull(order.paymentIntentId)
        val disputeId = "dp_dispute_rollback"
        val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
        `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(
            PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null),
        )
        doAnswer {
            assertEquals(2L, variantRepository.findById(variants.first()).orElseThrow().salesVolume)
            throw IllegalStateException("second SKU update failed")
        }.`when`(inventoryVariants).decrementSales(variants.last(), 1)
        val event = webhook("evt_dispute_rollback", "charge.dispute.closed", resource)
        service.handleWebhookEvent(event)

        val failure = assertFailsWith<IllegalStateException> { service.processWebhookEvent(event.id) }
        assertEquals("second SKU update failed", failure.message)

        val unchanged = reload(orderId)
        assertEquals(OrderStatus.DELETED, unchanged.status)
        assertEquals(OrderStatus.COMPLETED, unchanged.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.PAID, unchanged.paymentStatus)
        assertEquals(order.cancelReason, unchanged.cancelReason)
        assertEquals(null, webhookRepository.findById(event.id).orElseThrow().processedAt)
        assertInventory(variants, stock = 5, sales = 3)
        assertTrue(orderEvents(orderId).isEmpty())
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

    @ParameterizedTest
    @CsvSource("false,false,false", "true,false,false", "true,true,false", "true,false,true")
    fun `released remote label allocations retain stock protection after cancellation`(
        archived: Boolean,
        tracked: Boolean,
        reallocated: Boolean,
    ) {
        val suffix = "VOID-LABEL-${if (archived) 1 else 0}${if (tracked) 1 else 0}${if (reallocated) 1 else 0}"
        val order = createOrder(suffix, OrderStatus.PAID, OrderPaymentStatus.PAID).apply {
            itemsSubtotal = BigDecimal("30.00")
            totalAmount = itemsSubtotal
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val (allocatedVariant, unallocatedVariant) = createInventory(order, sales = 2, quantities = listOf(2, 1))
        val labelQuantity = if (reallocated) 2 else 1
        val trackingNo = "TRACK-$orderId"
        val shipmentNo = "SHIP-$orderId"
        val reason = "Void remote label"
        val shipmentId = requireNotNull(transactions.execute {
            val item = itemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).first()
            val shipment = Shipment(
                shipmentNo = shipmentNo, orderId = orderId, carrierCode = CarrierCode.FOUR_PX,
                status = ShipmentStatus.CANCEL_PENDING, trackingNo = trackingNo, trackingNoNormalized = trackingNo,
                shippingAddress = order.shippingAddress, createdBy = 99, cancelReason = reason,
            )
            entityManager.persist(shipment)
            entityManager.persist(ShipmentItem(shipment = shipment, orderItemId = requireNotNull(item.id), quantity = labelQuantity))
            requireNotNull(shipment.id)
        })
        val carrier = mock(Carrier::class.java)
        `when`(carrierRegistry.require(CarrierCode.FOUR_PX)).thenReturn(carrier)
        `when`(carrierRegistry.find(CarrierCode.FOUR_PX)).thenReturn(carrier)
        `when`(carrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = true, polling = false))
        `when`(carrier.normalizeTrackingNo(trackingNo)).thenReturn(trackingNo)
        `when`(carrier.cancelLabel(CancelLabelRequest(shipmentNo, trackingNo, "cancel:$shipmentNo")))
            .thenReturn(CancelLabelResult.CANCELLED_OR_NOT_FOUND)

        shipmentOutbox.handle(shipmentId, "SHIPMENT_CANCEL_REQUESTED")
        assertEquals(AllocationStatus.RELEASED, shipmentItems.findAllByShipment_IdOrderById(shipmentId).single().allocationStatus)
        assertEquals(ShipmentStatus.CANCELLED, transactions.execute {
            entityManager.find(Shipment::class.java, shipmentId).status
        })
        if (archived) {
            assertEquals(ShipmentStatus.DELETED, shipments.deleteShipment(shipmentNo, 99).status)
            assertFailsWith<ShipmentStatusException> { shipments.permanentlyDeleteShipment(shipmentNo, 99) }
        }
        if (tracked) {
            val pickup = TrackingEvent(
                trackingNo, "pickup-$orderId", "IN_TRANSIT", NormalizedTrackingStatus.IN_TRANSIT,
                location = null, description = null, occurredAt = clock.instant(), raw = null,
            )
            doAnswer {
                entityManager.persist(ShipmentTrack(
                    shipment = entityManager.getReference(Shipment::class.java, shipmentId),
                    carrierEventId = pickup.carrierEventId, statusCode = pickup.statusCode,
                    normalizedStatus = pickup.normalizedStatus, source = TrackSource.WEBHOOK, occurredAt = pickup.occurredAt,
                ))
                true
            }.`when`(shipmentTracks).insertOnConflictDoNothing(shipmentId, pickup, TrackSource.WEBHOOK)
            shipments.handleTrackingEvent(CarrierCode.FOUR_PX, pickup, TrackSource.WEBHOOK)
            assertEquals(pickup.carrierEventId, shipmentTracks.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId)
                .single().carrierEventId)
            transactions.executeWithoutResult {
                val shipment = entityManager.find(Shipment::class.java, shipmentId)
                assertEquals(ShipmentStatus.DELETED, shipment.status)
                assertNull(shipment.shippedAt)
            }
            assertEquals(OrderStatus.PAID, reload(orderId).status)
        }
        if (reallocated) {
            transactions.executeWithoutResult {
                val item = itemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).first()
                val replacement = Shipment(
                    shipmentNo = "$shipmentNo-REISSUED", orderId = orderId, carrierCode = CarrierCode.FOUR_PX,
                    status = ShipmentStatus.LABEL_CREATED, trackingNo = "$trackingNo-REISSUED",
                    shippingAddress = order.shippingAddress, createdBy = 99,
                )
                entityManager.persist(replacement)
                entityManager.persist(ShipmentItem(
                    shipment = replacement, orderItemId = requireNotNull(item.id), quantity = labelQuantity,
                ))
            }
        }
        val refund = refundDetails(order, "re_void_$orderId", PaymentRefundStatus.SUCCEEDED, order.totalAmount.toPlainString())
        `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(refund))
        repeat(2) { service.reconcilePayment(orderId) }

        assertEquals(OrderPaymentStatus.REFUNDED, reload(orderId).paymentStatus)
        assertInventory(listOf(allocatedVariant), stock = 7 - labelQuantity, sales = 0)
        assertInventory(listOf(unallocatedVariant), stock = 6, sales = 1)
        val reviews = orderEvents(orderId).filter { it.eventType == PaymentInventoryReview.EVENT_TYPE }
        if (tracked) {
            assertTrue(reviews.isEmpty())
        } else {
            val review = reviews.single()
            val payload = requireNotNull(PaymentInventoryReview.decodeOrNull(review.payload, orderId))
            assertEquals(PaymentInventoryReview.CARRIER_CUSTODY_ERROR, review.lastErrorCode)
            assertEquals(allocatedVariant, payload.variantId)
            assertEquals(labelQuantity, payload.quantity)
        }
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
        assertEquals(BigDecimal("20.00"), refunded.refundedAmount)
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

        val capturedAt = clock.instant().minus(Duration.ofDays(1))
        processWebhook(webhook("evt_deleted_paid", "checkout.session.async_payment_succeeded", checkoutSession(order), capturedAt))
        val refunding = reload(orderId)
        val attemptKey = assertNotNull(refunding.refundAttemptKey)

        assertEquals(OrderStatus.DELETED, refunding.status)
        assertEquals(OrderPaymentStatus.REFUNDING, refunding.paymentStatus)
        assertEquals("pi_DELETED", refunding.paymentIntentId)
        assertTrue(refunding.paymentCancellationPending)
        assertEquals(setOf("PAYMENT_CONFLICT_REFUND", PaymentSettlementEvidence.RECEIPT), orderEvents(orderId).map { it.eventType }.toSet())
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
        assertNull(refunded.paidAt)
        assertInventory(variants, stock = 5, sales = 0)
        verify(coordinator).refund("pi_DELETED", attemptKey)
        assertEquals(setOf("PAYMENT_CONFLICT_REFUND", "REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED", PaymentSettlementEvidence.RECEIPT),
            orderEvents(orderId).map { it.eventType }.toSet())
        assertEquals(4, orderEvents(orderId).size)
        val receiptDay = capturedAt.atOffset(ZoneOffset.UTC).toLocalDate()
        val receiptCsv = SettlementService.HEADER + "\n$receiptDay,PAYMENT,pi_DELETED,,USD,20,0,20"
        val receiptBatch = settlement.importStatement(99, "stripe", receiptDay, receiptCsv)
        val receipt = settlement.lines(receiptBatch, 0, false).single { it.orderNo == order.orderNo && it.kind == "PAYMENT" }
        assertEquals("", receipt.difference)
        val observedDay = clock.instant().atOffset(ZoneOffset.UTC).toLocalDate()
        val observed = settlement.importStatement(99, "stripe", observedDay, SettlementService.HEADER)
        assertTrue(settlement.lines(observed, 0, false).none { it.orderNo == order.orderNo && it.kind == "PAYMENT" })
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `refund first records the Stripe receipt by verified UTC day and keeps undated receipts unposted`(hasCaptureTime: Boolean) {
        val order = createOrder("FIRST-FULL-$hasCaptureTime")
        val id = order.id!!
        val intentId = order.paymentIntentId!!
        val variants = createInventory(order)
        checkoutSession(order)
        val captureTime = clock.instant().minusSeconds(60)
        if (hasCaptureTime) {
            outboxRepository.saveAndFlush(OutboxEvent(
                aggregateType = "PAYMENT", aggregateId = id, eventType = "STRIPE_WEBHOOK",
                payload = """{"checkoutSessionId":"${order.stripeCheckoutSessionId}","checkoutPaidAt":${captureTime.epochSecond}}""",
            ))
        }
        val refundId = "re_first_$hasCaptureTime"
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(refundDetails(order, refundId, PaymentRefundStatus.SUCCEEDED)))
        processWebhook(webhook("evt_full_first", "refund.updated", stripeRefund(order, refundId, "succeeded")))
        assertNull(reload(id).paidAt)
        assertEquals(OrderStatus.REFUNDED, reload(id).status)
        assertFalse(orderEvents(id).any { it.eventType == "PAID" })
        assertInventory(variants, stock = 6, sales = 0)

        val day = captureTime.atOffset(ZoneOffset.UTC).toLocalDate()
        val confirmation = orderEvents(id).single { it.eventType == "REFUND_CONFIRMED" }
        jdbc.update("update domain_outbox set created_at = ? where id = ?", captureTime.atOffset(ZoneOffset.UTC), confirmation.id)
        val statement = SettlementService.HEADER +
            "\n$day,PAYMENT,$intentId,,USD,20,0,20\n$day,REFUND,$intentId,$refundId,USD,-20,0,-20"
        val batch = settlement.importStatement(99, "stripe", day, statement)
        val rows = settlement.lines(batch, 0, false).filter { it.orderNo == order.orderNo }
        assertEquals("", rows.single { it.kind == "REFUND" }.difference)
        val payment = rows.single { it.kind == "PAYMENT" }
        if (hasCaptureTime) {
            assertEquals(order.totalAmount, payment.localGross)
            assertEquals("", payment.difference)
        } else {
            assertNull(payment.localGross)
            assertTrue("LOCAL_UNVERIFIED" in payment.difference)
            assertTrue(settlement.lines(batch, 0, false).any { it.paymentRef == intentId && it.difference == "CHANNEL_ONLY" })
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `created refund identity survives delayed list visibility and retry`(latePayment: Boolean, listFails: Boolean) {
        val suffix = "CREATE-$latePayment-$listFails"
        val order = if (latePayment) createOrder(suffix, OrderStatus.CANCELLED, OrderPaymentStatus.CANCELLED)
            else createOrder(suffix, OrderStatus.REFUNDING, OrderPaymentStatus.REFUNDING)
        val orderId = requireNotNull(order.id)
        if (latePayment) {
            processWebhook(webhook("evt_late", "checkout.session.async_payment_succeeded", checkoutSession(order)))
        } else {
            order.refundAttemptKey = "requested-$suffix"
            order.refundPreviousStatus = OrderStatus.PAID
            order.refundPreviousPaymentStatus = OrderPaymentStatus.PAID
            order.refundRequestedAt = LocalDateTime.now(clock)
            orderRepository.saveAndFlush(order)
        }
        val attemptKey = assertNotNull(reload(orderId).refundAttemptKey)
        val paymentId = requireNotNull(order.paymentIntentId)
        val refundId = "re_$suffix"
        val refund = refundDetails(order, refundId, PaymentRefundStatus.SUCCEEDED, attemptKey = attemptKey)
        var listCalls = 0
        `when`(stripeService.listPaymentRefunds(paymentId)).thenAnswer {
            when (++listCalls) {
                2 -> {
                    assertEquals(refundId, reload(orderId).stripeRefundId)
                    if (listFails) throw PaymentProviderException(
                        PaymentProviderId("stripe"), PaymentProviderError.TEMPORARILY_UNAVAILABLE,
                        retryable = true, message = "Simulated listing failure",
                    )
                    emptyList<StripeRefundDetails>()
                }
                1, 3 -> emptyList<StripeRefundDetails>()
                else -> listOf(refund)
            }
        }
        `when`(coordinator.refund(paymentId, attemptKey)).thenReturn(stripeRefund(order, refundId, "succeeded"))

        val error = assertFailsWith<RuntimeException> { service.reconcilePayment(orderId) }
        if (listFails) assertTrue(error is PaymentProviderException)
        else assertEquals("Created refund is not yet queryable", error.message)
        assertEquals(refundId, reload(orderId).stripeRefundId)
        assertEquals(OrderPaymentStatus.REFUNDING, reload(orderId).paymentStatus)
        assertEquals(listOf("REFUND_REQUESTED_NOTICE"), orderEvents(orderId).map { it.eventType }.filter { it.startsWith("REFUND_") })

        repeat(3) { service.reconcilePayment(orderId) }
        verify(coordinator).refund(paymentId, attemptKey)
        assertEquals(OrderPaymentStatus.REFUNDED, reload(orderId).paymentStatus)
        assertEquals(BigDecimal("20.00"), reload(orderId).refundedAmount)
        val notices = orderEvents(orderId).filter { it.eventType in setOf("REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED") }
        assertEquals(2, notices.size)
        assertEquals(setOf("REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED"), notices.map { it.eventType }.toSet())
        assertTrue(notices.all { PaymentRefundNoticeCodec.decode(it.payload).refund.providerRefundId == refundId })
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `historical bound refund with no delivery proof retains verified details for one manual review`(hasMetadata: Boolean) {
        val order = createOrder("HISTORICAL-REQUEST-$hasMetadata", OrderStatus.CANCELLED, OrderPaymentStatus.REFUNDING).apply {
            refundAttemptKey = "historic-cancelled-attempt"
            stripeRefundId = "re_historical_request_$hasMetadata"
            refundRequestedAt = LocalDateTime.now(clock).minusDays(60)
            paymentCancellationPending = true
        }
        orderRepository.saveAndFlush(order)
        val orderId = requireNotNull(order.id)
        val pending = refundDetails(
            order, requireNotNull(order.stripeRefundId), PaymentRefundStatus.PENDING,
            attemptKey = order.refundAttemptKey.takeIf { hasMetadata },
        )
        `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(
            listOf(pending.copy(attemptKey = "different-attempt")), listOf(pending),
        )

        assertFailsWith<IllegalStateException> { service.reconcileConflictRefund(orderId) }
        assertTrue(orderEvents(orderId).isEmpty())
        repeat(2) { service.reconcileConflictRefund(orderId) }

        val task = orderEvents(orderId).single()
        assertEquals("REFUND_REQUESTED_NOTICE", task.eventType)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, task.status)
        assertEquals(PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE, task.lastErrorCode)
        assertTrue(PaymentRefundNoticeCodec.replayBlockReason(task).orEmpty().contains("邮件投递记录"))
        val notice = PaymentRefundNoticeCodec.decode(task.payload)
        assertEquals(pending.refund, notice.refund)
        assertEquals(order.refundRequestedAt.takeIf { hasMetadata }, notice.requestedAt)
        assertEquals(order.refundAttemptKey.takeIf { hasMetadata }, notice.refundAttemptKey)
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `legacy confirmation with unknown refund identity prevents automatic confirmation backfill`() {
        val order = createOrder("HISTORICAL-CONFIRM", OrderStatus.REFUNDED, OrderPaymentStatus.REFUNDED)
        val orderId = requireNotNull(order.id)
        outboxRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = orderId, eventType = "REFUND_CONFIRMED",
                payload = """{"orderId":$orderId}""", status = OutboxEvent.Status.ACKNOWLEDGED,
                acknowledgedAt = clock.instant(),
            ),
        )
        val refund = refundDetails(order, "re_historical_confirmation", PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds(requireNotNull(order.paymentIntentId))).thenReturn(listOf(refund))

        repeat(2) { service.reconcilePayment(orderId) }

        val confirmations = orderEvents(orderId).filter { it.eventType == "REFUND_CONFIRMED" }
        assertEquals(2, confirmations.size)
        val review = confirmations.single { it.status == OutboxEvent.Status.NEEDS_REPLAY }
        assertEquals(PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE, review.lastErrorCode)
        assertEquals(refund.refund, PaymentRefundNoticeCodec.decode(review.payload).refund)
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

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `payment recovery finds older refund reversals and only applies existing replacement refunds`(archived: Boolean) {
        val order = createOrder("REPAIR-REFUND-$archived", OrderStatus.PAID, OrderPaymentStatus.PAID).apply {
            paidAt = clock.instant().minus(Duration.ofDays(60))
        }.let(orderRepository::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val intentId = requireNotNull(order.paymentIntentId)
        val variants = createInventory(order, sales = 1)
        val original = refundDetails(order, "re_original_$archived", PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(original))
        service.reconcilePayment(orderId)
        if (archived) {
            transactions.executeWithoutResult {
                requireNotNull(orderRepository.lockById(orderId)).apply {
                    status = OrderStatus.DELETED
                    deletedPreviousStatus = OrderStatus.REFUNDED
                }
            }
        }
        val reversed = refundDetails(order, original.refund.providerRefundId, PaymentRefundStatus.FAILED)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(reversed))
        service.reconcilePayment(orderId)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, reload(orderId).paymentStatus)
        assertEquals(archived, reload(orderId).paymentCancellationPending)
        assertEquals(
            listOf(orderId),
            orderRepository.findPaymentRecoveryIds(orderId - 1, PageRequest.of(0, 1)),
        )

        service.reconcilePayment(orderId)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, reload(orderId).paymentStatus)
        val replacementId = "re_replacement_$archived"
        val pending = refundDetails(order, replacementId, PaymentRefundStatus.PROCESSING)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(reversed, pending))
        repeat(2) { service.reconcilePayment(orderId) }
        assertEquals(OrderPaymentStatus.REFUNDING, reload(orderId).paymentStatus)
        assertEquals(replacementId, reload(orderId).stripeRefundId)

        val replacement = refundDetails(order, replacementId, PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(reversed, replacement))
        repeat(2) { service.reconcilePayment(orderId) }
        val recovered = reload(orderId)
        assertEquals(if (archived) OrderStatus.DELETED else OrderStatus.REFUNDED, recovered.status)
        assertEquals(OrderStatus.REFUNDED.takeIf { archived }, recovered.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.REFUNDED, recovered.paymentStatus)
        assertEquals(0, recovered.refundedAmount.compareTo(order.totalAmount))
        assertFalse(recovered.paymentCancellationPending)
        assertTrue(recovered.refundInventoryApplied)
        assertTrue(orderId !in orderRepository.findPaymentRecoveryIds(orderId - 1, PageRequest.of(0, 1)))
        assertInventory(variants, stock = 6, sales = 0)
        assertEquals(2, orderEvents(orderId).count { it.eventType == "REFUND_CONFIRMED" })
        assertEquals(1, orderEvents(orderId).count { it.eventType == "REFUNDED" })
        val events = orderEvents(orderId)
        val reversal = events.single { it.eventType == PaymentSettlementEvidence.REFUND_REVERSAL }
        val day = requireNotNull(reversal.acknowledgedAt).atOffset(ZoneOffset.UTC).toLocalDate()
        val originalDay = day.minusDays(if (archived) 1 else 0)
        val originalId = original.refund.providerRefundId
        for (event in events.filter { it.eventType == "REFUND_CONFIRMED" }) {
            val reference = PaymentRefundNoticeCodec.decode(event.payload).refund.providerRefundId
            val postedAt = (if (reference == originalId) originalDay else day).atTime(8, 0).atOffset(ZoneOffset.UTC)
            jdbc.update("update domain_outbox set created_at = ? where id = ?", postedAt, event.id)
        }
        val originalLine = "$originalDay,REFUND,$intentId,$originalId,USD,-20,0,-20"
        val csv = buildString {
            appendLine(SettlementService.HEADER)
            if (originalDay == day) appendLine(originalLine)
            appendLine("$day,REVERSAL,$intentId,$originalId,USD,20,0,20")
            appendLine("$day,REFUND,$intentId,$replacementId,USD,-20,0,-20")
        }
        val batch = settlement.importStatement(99, "stripe", day, csv)
        val rows = settlement.lines(batch, 0, false).filter { it.orderNo == order.orderNo }
        assertEquals(if (archived) 2 else 3, rows.size)
        assertTrue(rows.all { it.difference.isEmpty() })
        assertEquals(0, rows.sumOf { -it.localGross!! }.compareTo(if (archived) BigDecimal.ZERO else order.totalAmount))
        if (archived) {
            val oldBatch = settlement.importStatement(99, "stripe", originalDay, SettlementService.HEADER + "\n" + originalLine)
            val old = settlement.lines(oldBatch, 0, false).single { it.orderNo == order.orderNo }
            assertEquals("", old.difference)
            assertEquals(0, old.localGross!!.compareTo(order.totalAmount.negate()))
        }
        verifyNoInteractions(coordinator)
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

    @ParameterizedTest
    @CsvSource("loss,true", "reversal,false", "reversal,true")
    fun `settled order keeps its financial state when dispatched parcel is signed twice`(settlement: String, archive: Boolean) {
        val order = createOrder("SIGN-$settlement-$archive", OrderStatus.SHIPPED, OrderPaymentStatus.PAID)
        val orderId = requireNotNull(order.id)
        val intentId = requireNotNull(order.paymentIntentId)
        val variants = createInventory(order, sales = 2)
        val shipmentNo = "SIGN-$orderId"
        val shippedAt = clock.instant().minusSeconds(60)
        val shipmentId = requireNotNull(transactions.execute {
            val parcel = Shipment(
                shipmentNo = shipmentNo, orderId = orderId, status = ShipmentStatus.IN_TRANSIT,
                trackingNo = shipmentNo, trackingNoNormalized = shipmentNo, shippedAt = shippedAt,
                shippingAddress = order.shippingAddress, createdBy = 99,
            )
            entityManager.persist(parcel)
            itemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
                entityManager.persist(ShipmentItem(shipment = parcel, orderItemId = requireNotNull(it.id), quantity = it.quantity))
            }
            requireNotNull(orderRepository.lockById(orderId)).shippedAt = shippedAt
            requireNotNull(parcel.id)
        })
        if (settlement == "loss") {
            val disputeId = "dp_sign_$orderId"
            val resource = Dispute().apply { id = disputeId; paymentIntent = intentId }
            `when`(stripeDisputeService.retrieve(disputeId, intentId)).thenReturn(
                PaymentDisputeCase(disputeId, "lost", order.totalAmount, "USD", "fraudulent", null),
            )
            processWebhook(webhook("evt_sign_$orderId", "charge.dispute.closed", resource))
        } else {
            val refundId = "re_sign_$orderId"
            for (status in listOf(PaymentRefundStatus.SUCCEEDED, PaymentRefundStatus.FAILED)) {
                `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(listOf(refundDetails(order, refundId, status)))
                service.reconcilePayment(orderId)
            }
        }
        val settledStatus = if (settlement == "loss") OrderStatus.CANCELLED else OrderStatus.REFUNDED
        assertEquals(settledStatus, reload(orderId).status)
        if (archive) transactions.executeWithoutResult {
            requireNotNull(orderRepository.lockById(orderId)).apply {
                deletedPreviousStatus = status
                status = OrderStatus.DELETED
            }
        }
        val before = reload(orderId)
        assertEquals(if (settlement == "loss") OrderPaymentStatus.CANCELLED else OrderPaymentStatus.REFUND_FAILED, before.paymentStatus)
        assertInventory(variants, stock = 5, sales = 1)
        // H2 lacks the PostgreSQL tracking INSERT ON CONFLICT. A repeated insert here
        // would hit the real unique constraint; idempotent command replay must skip it.
        val fallbackEvent = mock(TrackingEvent::class.java)
        doAnswer { invocation ->
            val event = invocation.getArgument<TrackingEvent>(1)
            entityManager.persist(ShipmentTrack(
                shipment = entityManager.getReference(Shipment::class.java, shipmentId),
                carrierEventId = event.carrierEventId, statusCode = event.statusCode,
                normalizedStatus = event.normalizedStatus, source = TrackSource.MANUAL, occurredAt = event.occurredAt,
            ))
            true
        }.`when`(shipmentTracks).insertOnConflictDoNothing(
            eq(shipmentId), any(TrackingEvent::class.java) ?: fallbackEvent, eq(TrackSource.MANUAL) ?: TrackSource.MANUAL,
        )
        repeat(2) {
            val receipt = shipments.markManualDelivered(shipmentNo, null, "received", 99, "sign-$orderId")
            assertEquals(ShipmentStatus.DELIVERED, receipt.shipment.status)
            assertEquals(NormalizedTrackingStatus.DELIVERED, receipt.tracks.single().normalizedStatus)
        }
        val after = reload(orderId)
        assertEquals(if (archive) OrderStatus.DELETED else settledStatus, after.status)
        assertEquals(settledStatus.takeIf { archive }, after.deletedPreviousStatus)
        assertEquals(before.paymentStatus, after.paymentStatus)
        assertEquals(before.cancelReason, after.cancelReason)
        assertEquals(before.refundedAmount, after.refundedAmount)
        assertEquals(before.refundInventoryApplied, after.refundInventoryApplied)
        assertNull(after.deliveredAt)
        assertTrue(orderEvents(orderId).none { it.eventType == "DELIVERED" })
        assertEquals(1, outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("SHIPMENT", shipmentId, "SHIPMENT_DELIVERED").size)
        assertInventory(variants, stock = 5, sales = 1)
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

    private fun createInventory(
        order: OrderEntity,
        sales: Int = 0,
        quantities: List<Int> = listOf(1, 1),
    ): List<Long> = requireNotNull(transactions.execute {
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
        variants.zip(quantities).forEach { (variant, quantity) ->
            itemRepository.saveAndFlush(
                OrderItem(
                    order = order,
                    productId = requireNotNull(product.id),
                    variantId = requireNotNull(variant.id),
                    sku = variant.sku,
                    productSnapshot = "{}",
                    unitPrice = BigDecimal("10.00"),
                    quantity = quantity,
                    lineTotal = BigDecimal("10.00") * quantity.toBigDecimal(),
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
            this.status = "complete"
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

    private fun webhook(id: String, type: String, eventObject: StripeObject, occurredAt: Instant? = null): Event {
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
            `when`(it.created).thenReturn(occurredAt?.epochSecond)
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
