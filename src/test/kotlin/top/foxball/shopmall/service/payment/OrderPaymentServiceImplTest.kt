package top.foxball.shopmall.service.payment

import com.stripe.model.Dispute
import com.stripe.model.Event
import com.stripe.model.EventDataObjectDeserializer
import com.stripe.model.Refund
import com.stripe.model.StripeObject
import com.stripe.model.checkout.Session
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.ShipmentTrackRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.impl.PaymentInventoryService
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.impl.CheckoutCompletionTimeUnavailableException
import top.foxball.shopmall.service.impl.OrderPaymentServiceImpl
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
import top.foxball.shopmall.service.payMent.stripe.StripeDisputeService
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import top.foxball.shopmall.shared.PaymentOperationBusyException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrderPaymentServiceImplTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
    private val productVariantRepository = mock(ProductVariantRepository::class.java)
    private val shipmentRepository = mock(ShipmentRepository::class.java)
    private val shipmentItemRepository = mock(ShipmentItemRepository::class.java)
    private val webhookRepository = mock(StripeWebhookEventRepository::class.java)
    private val outboxRepository = mock(OutboxEventRepository::class.java)
    private val eventPublisher = mock(DomainEventPublisher::class.java)
    private val coordinator = mock(PaymentIntentCoordinator::class.java)
    private val adminAccessService = mock(AdminAccessService::class.java)
    private val stripeService = mock(StripeService::class.java)
    private val stripeDisputeService = mock(StripeDisputeService::class.java)
    private var now = Instant.parse("2026-07-28T08:00:00Z")
    private val clock = mock(Clock::class.java)
    private val paymentInventoryService = PaymentInventoryService(
        orderItemRepository, productVariantRepository, shipmentRepository, shipmentItemRepository,
        mock(ShipmentTrackRepository::class.java),
        outboxRepository, eventPublisher, mock(CarrierRegistry::class.java), clock,
    )
    private val service = OrderPaymentServiceImpl(
        orderRepository = orderRepository,
        orderItemRepository = orderItemRepository,
        webhookEventRepository = webhookRepository,
        outboxEventRepository = outboxRepository,
        eventPublisher = eventPublisher,
        paymentIntentCoordinator = coordinator,
        adminAccessService = adminAccessService,
        stripeService = stripeService,
        stripeDisputeService = stripeDisputeService,
        paymentInventoryService = paymentInventoryService,
        clock = clock,
        transactionManager = top.foxball.shopmall.support.NoOpTransactionManager(),
    )

    init {
        `when`(clock.instant()).thenAnswer { now }
        `when`(clock.zone).thenReturn(ZoneOffset.UTC)
        `when`(stripeService.provider).thenReturn(PaymentProviderId("stripe"))
        `when`(outboxRepository.findRefundConfirmationPayloads(10)).thenAnswer {
            mockingDetails(eventPublisher).invocations
                .filter { it.arguments[2] == "REFUND_CONFIRMED" }
                .map { it.getArgument<String>(3) }
        }
        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "REFUND_REQUESTED_NOTICE"))
            .thenAnswer {
                mockingDetails(eventPublisher).invocations.filter { it.arguments[2] == "REFUND_REQUESTED_NOTICE" }
                    .map { OutboxEvent(payload = it.getArgument<String>(3)) }
            }
    }

    @Test
    fun `full loss preserves collection evidence and blocks checkout and refund replay`() {
        val order = paidOrder()
        val originalPaidAt = order.paidAt
        bindOrder(order)
        stubInventory(order)
        val dispute = Dispute().apply { id = "dp_lost"; paymentIntent = "pi_order" }
        val lost = PaymentDisputeCase("dp_lost", "lost", order.totalAmount, "USD", "fraudulent", null)
        val saved = mutableListOf<OutboxEvent>()
        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "PAYMENT_DISPUTE"))
            .thenAnswer { saved.toList() }
        `when`(outboxRepository.save(org.mockito.ArgumentMatchers.any(OutboxEvent::class.java))).thenAnswer {
            it.getArgument<OutboxEvent>(0).also { task -> if (task !in saved) saved += task }
        }
        `when`(stripeDisputeService.retrieve("dp_lost", "pi_order")).thenReturn(lost)
        processWebhook(webhook("evt_dispute_lost", "charge.dispute.closed", dispute))
        processWebhook(webhook("evt_dispute_repeat", "charge.dispute.updated", dispute))
        assertEquals(lost, PaymentDisputeCase.decodeOrNull(saved.single().payload))
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, saved.single().status)
        assertNull(order.stripeRefundId)
        assertNull(order.refundedAt)
        assertEquals(0, order.refundedAmount.signum())

        service.reconcileCancellation(10)
        service.reconcileRequestedRefund(10, null)
        service.reconcileConflictRefund(10, null)
        verifyNoInteractions(coordinator, stripeService)
        val session = checkoutSession()
        processWebhook(webhook("evt_checkout_after_loss", "checkout.session.completed", session))
        val refund = refundDetails("re_real_before_loss", PaymentRefundStatus.SUCCEEDED, amount = "5.00")
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(listOf(refund))
        processWebhook(webhook("evt_refund_after_loss", "refund.updated", stripeRefund("re_real_before_loss", "succeeded")))
        val admin = service.reconcileAdminPayment(99, order.orderNo)

        `when`(stripeDisputeService.retrieve("dp_lost", "pi_order")).thenReturn(lost.copy(providerStatus = "won"))
        processWebhook(webhook("evt_late_win", "charge.dispute.updated", dispute))
        processWebhook(webhook("evt_late_win_repeat", "charge.dispute.updated", dispute))
        assertEquals("won", PaymentDisputeCase.decodeOrNull(saved.single().payload)?.providerStatus)
        assertEquals("STRIPE_CHARGEBACK_LATE_WIN_REVIEW_REQUIRED", saved.single().lastErrorCode)
        assertEquals(OrderStatus.CANCELLED, admin.orderStatus)
        assertEquals(OrderPaymentStatus.CANCELLED, admin.paymentStatus)
        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.CANCELLED, order.paymentStatus)
        assertEquals("STRIPE_CHARGEBACK_LOST", order.cancelReason)
        assertEquals(originalPaidAt, order.paidAt)
        assertEquals(BigDecimal("5.00"), order.refundedAmount)
        assertFalse(order.paymentCancellationPending)
        assertEquals(listOf("re_real_before_loss"), refundNoticeIds("REFUND_CONFIRMED"))
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        verify(coordinator, never()).cancelOrRefund("cs_order", "pi_order", "${order.orderNo}:cancelled-order-refund")
    }

    @Test
    fun `partial loss and a previous loss that now shows won cannot close the order`() {
        val order = paidOrder()
        bindOrder(order)
        stubInventory(order)
        val resource = Dispute().apply { id = "dp_partial"; paymentIntent = "pi_order" }
        val partial = PaymentDisputeCase("dp_partial", "lost", BigDecimal("20.00"), "USD", null, null)
        val previous = partial.copy(disputeId = "dp_previous", amount = BigDecimal("10.00"))
        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "PAYMENT_DISPUTE"))
            .thenReturn(listOf(OutboxEvent(payload = previous.encode())))
        `when`(stripeDisputeService.retrieve("dp_partial", "pi_order")).thenReturn(partial)
        `when`(stripeDisputeService.retrieve("dp_previous", "pi_order")).thenReturn(previous.copy(providerStatus = "won"))

        processWebhook(webhook("evt_partial_lost", "charge.dispute.closed", resource))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        verifyNoInteractions(productVariantRepository)
    }

    @Test
    fun `full chargeback keeps shipped stock out of inventory and cancels only the unshipped label`() {
        val order = paidOrder().apply { status = OrderStatus.SHIPPED; shippedAt = now.minusSeconds(30) }
        bindOrder(order)
        val shipped = Shipment(id = 30, orderId = 10, status = ShipmentStatus.IN_TRANSIT)
        val unshipped = Shipment(id = 32, orderId = 10, status = ShipmentStatus.LABEL_CREATED)
        val shippedItem = OrderItem(id = 1, order = order, productId = 180, variantId = 18, sku = "SHIPPED", quantity = 2)
        val unshippedItem = OrderItem(id = 2, order = order, productId = 181, variantId = 19, sku = "UNSHIPPED", quantity = 1)
        `when`(shipmentRepository.lockAllByOrderId(10)).thenReturn(listOf(shipped, unshipped))
        `when`(shipmentItemRepository.findAllByShipment_IdInOrderByShipment_IdAscIdAsc(listOf(30L, 32L))).thenReturn(
            listOf(ShipmentItem(id = 31, shipment = shipped, orderItemId = 1, orderItemSnapshot = "shipped", quantity = 2)),
        )
        `when`(orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(10)).thenReturn(listOf(shippedItem, unshippedItem))
        val resource = Dispute().apply { id = "dp_shipped"; paymentIntent = "pi_order" }
        `when`(stripeDisputeService.retrieve("dp_shipped", "pi_order")).thenReturn(
            PaymentDisputeCase("dp_shipped", "lost", order.totalAmount, "USD", null, null),
        )

        processWebhook(webhook("evt_shipped_loss", "charge.dispute.closed", resource))
        processWebhook(webhook("evt_shipped_loss_repeat", "charge.dispute.updated", resource))

        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(now.minusSeconds(30), order.shippedAt)
        assertEquals(ShipmentStatus.IN_TRANSIT, shipped.status)
        assertTrue(unshipped.status in setOf(ShipmentStatus.CANCELLED, ShipmentStatus.CANCEL_PENDING))
        assertEquals("STRIPE_CHARGEBACK_LOST", unshipped.cancelReason)
        verify(productVariantRepository, never()).restock(18, 2)
        verify(productVariantRepository).restock(19, 1)
    }

    @Test
    fun `lost dispute after timeout does not restock already released inventory or request a refund`() {
        val order = paidOrder().apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.REFUNDING
            paymentCancellationPending = true
            cancelReason = "PAYMENT_TIMEOUT"
            paidAt = null
            cancelledAt = now.minusSeconds(60)
        }
        bindOrder(order)
        stubInventory(order)
        val resource = Dispute().apply { id = "dp_timeout"; paymentIntent = "pi_order" }
        `when`(stripeDisputeService.retrieve("dp_timeout", "pi_order")).thenReturn(
            PaymentDisputeCase("dp_timeout", "lost", order.totalAmount, "USD", null, null),
        )

        processWebhook(webhook("evt_timeout_lost", "charge.dispute.closed", resource))
        service.reconcileCancellation(10)
        service.reconcileConflictRefund(10, null)

        assertEquals(now.minusSeconds(60), order.cancelledAt)
        assertEquals(OrderPaymentStatus.CANCELLED, order.paymentStatus)
        assertFalse(order.paymentCancellationPending)
        verifyNoInteractions(productVariantRepository, coordinator)
    }

    @Test
    fun `funds captured while the query crosses the deadline use the provider completion time`() {
        val deadline = now.plusSeconds(1)
        val order = pendingOrder().apply { expiresAt = deadline }
        bindOrder(order)
        stubInventory(order)
        val amount = PaymentAmount(order.totalAmount, order.currency)
        val paid = StripeCheckoutSession("cs_order", "pi_order", null, "complete", null, "paid", amount, PaymentStatus.SUCCEEDED)
        `when`(stripeService.retrieveCheckoutSession("cs_order")).thenReturn(paid)
        `when`(stripeService.queryPayment(PaymentQueryRequest("pi_order"))).thenAnswer {
            now = deadline.plusSeconds(2)
            PaymentTransaction("pi_order", amount, PaymentStatus.SUCCEEDED, amountReceived = amount)
        }
        `when`(stripeService.checkoutCompletedAt(paid, null)).thenReturn(deadline.plusSeconds(1))

        service.reconcilePayment(10)
        service.reconcileAdminPayment(99, order.orderNo)

        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals("STRIPE_CHECKOUT_COMPLETED_AFTER_DEADLINE", order.cancelReason)
        assertEquals(1, refundJobKeys("PAYMENT_CONFLICT_REFUND").size)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository, never()).incrementSales(18, 2)
    }

    @Test
    fun `missing checkout evidence holds stock until signed completion confirms a timely delayed payment`() {
        val deadline = now.minusSeconds(600)
        val order = pendingOrder().apply { expiresAt = deadline; paymentStatus = OrderPaymentStatus.PROCESSING }
        bindOrder(order)
        stubInventory(order)
        checkoutSession()

        assertFailsWith<CheckoutCompletionTimeUnavailableException> { service.reconcilePayment(10) }
        assertEquals(OrderPaymentStatus.PROCESSING, order.paymentStatus)
        verifyNoInteractions(productVariantRepository)

        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("PAYMENT", 10, "STRIPE_WEBHOOK"))
            .thenReturn(listOf(OutboxEvent(payload = """{"checkoutSessionId":"cs_order","checkoutCompletedAt":${deadline.epochSecond}}""")))
        service.reconcilePayment(10)

        assertEquals(OrderStatus.PAID, order.status)
        verify(productVariantRepository).incrementSales(18, 2)
        verify(productVariantRepository, never()).restock(18, 2)
    }

    @Test
    fun `checkout confirmed before the deadline does not query event timing`() {
        val order = pendingOrder().apply { expiresAt = now.plusSeconds(60) }
        bindOrder(order)
        stubInventory(order)
        checkoutSession()
        val paid = stripeService.retrieveCheckoutSession("cs_order")

        service.reconcilePayment(10)

        assertEquals(OrderStatus.PAID, order.status)
        verify(stripeService, never()).checkoutCompletedAt(paid, null)
        verify(outboxRepository, never()).findAllByAggregateTypeAndAggregateIdAndEventType("PAYMENT", 10, "STRIPE_WEBHOOK")
    }

    @Test
    fun `dispute webhooks update the same fulfillment hold from current Stripe status`() {
        val order = paidOrder()
        bindOrder(order)
        val resource = Dispute().apply { id = "dp_order"; paymentIntent = "pi_order" }
        val current = PaymentDisputeCase("dp_order", "needs_response", order.totalAmount, "USD", "fraudulent", null)
        val saved = mutableListOf<OutboxEvent>()
        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "PAYMENT_DISPUTE"))
            .thenAnswer { saved.toList() }
        `when`(outboxRepository.save(org.mockito.ArgumentMatchers.any(OutboxEvent::class.java))).thenAnswer {
            it.getArgument<OutboxEvent>(0).also { task -> if (task !in saved) saved += task }
        }
        `when`(stripeDisputeService.retrieve("dp_order", "pi_order")).thenReturn(current)
        processWebhook(webhook("evt_dispute_created", "charge.dispute.created", resource))
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, saved.single().status)
        assertEquals(current, PaymentDisputeCase.decodeOrNull(saved.single().payload))
        assertEquals(OrderStatus.PAID, order.status)

        `when`(stripeDisputeService.retrieve("dp_order", "pi_order")).thenReturn(current.copy(providerStatus = "won"))
        processWebhook(webhook("evt_dispute_closed", "charge.dispute.closed", resource))
        processWebhook(webhook("evt_late_dispute_update", "charge.dispute.updated", resource))
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, saved.single().status)
        assertEquals("won", PaymentDisputeCase.decodeOrNull(saved.single().payload)?.providerStatus)
    }

    @Test
    fun `reconciliation discovers a missed refund and restores a recoverable balance after reversal`() {
        val order = paidOrder()
        bindOrder(order)
        stubInventory(order)
        val successful = refundDetails("re_external", PaymentRefundStatus.SUCCEEDED)
        val failed = refundDetails("re_external", PaymentRefundStatus.FAILED)
        val recovered = refundDetails("re_replacement", PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(successful), listOf(failed), listOf(recovered, failed),
        )

        service.reconcilePayment(10)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        val reversal = service.queryAdminRefundStatus(99, order.orderNo)
        assertEquals(OrderStatus.REFUNDED, reversal.orderStatus)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, reversal.paymentStatus)
        assertEquals(order.totalAmount, reversal.remainingRefundableAmount)

        service.queryAdminRefundStatus(99, order.orderNo)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        assertEquals(listOf("re_external", "re_replacement"), refundNoticeIds("REFUND_CONFIRMED"))
    }

    @Test
    fun `full authorized amount cannot mask a smaller Stripe capture`() {
        val order = pendingOrder()
        bindOrder(order)
        checkoutSession()
        `when`(stripeService.queryPayment(PaymentQueryRequest("pi_order"))).thenReturn(
            PaymentTransaction("pi_order", PaymentAmount(order.totalAmount, "USD"), PaymentStatus.SUCCEEDED,
                amountReceived = PaymentAmount(BigDecimal("5.00"), "USD")),
        )
        assertEquals(false, service.queryAdminPaymentStatus(99, order.orderNo).amountMatchesOrder)
        assertFailsWith<OrderStatusException> { service.reconcileAdminPayment(99, order.orderNo) }
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, order.paymentStatus)
        verifyNoInteractions(productVariantRepository)
    }

    @Test
    fun `duplicate webhook event stops after idempotency claim`() {
        val event = mock(Event::class.java)
        `when`(event.id).thenReturn("evt_duplicate")
        `when`(event.type).thenReturn("checkout.session.completed")
        `when`(webhookRepository.claim("evt_duplicate", "checkout.session.completed")).thenReturn(0)

        service.handleWebhookEvent(event)

        verifyNoInteractions(orderRepository, orderItemRepository, productVariantRepository, eventPublisher)
    }

    @Test
    fun `supported webhook deserialization failure is retryable`() {
        val event = webhook("evt_unreadable", "checkout.session.completed", null)

        assertFailsWith<IllegalStateException> { service.handleWebhookEvent(event) }

        verifyNoInteractions(orderRepository, orderItemRepository, productVariantRepository, eventPublisher)
    }

    @Test
    fun `webhook without a bound Session can be retried`() {
        val event = webhook(
            "evt_not_bound", "checkout.session.completed",
            checkoutSession("cs_not_bound", "pi_not_bound", "paid"),
        )

        service.handleWebhookEvent(event)
        repeat(2) { assertFailsWith<IllegalStateException> { service.processWebhookEvent(event.id) } }

        verify(webhookRepository).claim("evt_not_bound", "checkout.session.completed")
        verify(orderRepository, times(2)).findByStripeCheckoutSessionId("cs_not_bound")
        assertNull(webhookRepository.findById(event.id).orElseThrow().processedAt)
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `distinct paid events attach PaymentIntent and apply sales and paid notification once`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)

        processWebhook(webhook("evt_completed", "checkout.session.completed", checkoutSession()))
        processWebhook(webhook("evt_async_paid", "checkout.session.async_payment_succeeded", checkoutSession()))
        processWebhook(webhook("evt_paid_again", "checkout.session.completed", checkoutSession()))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertEquals("pi_order", order.paymentIntentId)
        assertEquals(clock.instant(), order.paidAt)
        verify(productVariantRepository).incrementSales(18, 2)
        verify(productVariantRepository, never()).restock(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "PAID", "{\"orderId\":10}")
    }

    @Test
    fun `paid order ignores late expired failed and unpaid completed events`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)
        processWebhook(webhook("evt_paid", "checkout.session.completed", checkoutSession()))

        listOf("expired", "async_payment_failed", "completed").forEach { suffix ->
            processWebhook(
                webhook("evt_late_$suffix", "checkout.session.$suffix", checkoutSession(paymentStatus = "unpaid")),
            )
        }

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertNull(order.cancelledAt)
        verify(productVariantRepository).incrementSales(18, 2)
        verify(productVariantRepository, never()).restock(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "PAID", "{\"orderId\":10}")
        verify(eventPublisher, never()).publishInTx("ORDER", 10, "CANCELLED", "{\"orderId\":10}")
    }

    @Test
    fun `unpaid completed and expired keep delayed payment processing and its reserved stock`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)

        processWebhook(
            webhook("evt_processing", "checkout.session.completed", checkoutSession(paymentStatus = "unpaid")),
        )
        processWebhook(
            webhook("evt_expired", "checkout.session.expired", checkoutSession(paymentStatus = "unpaid")),
        )

        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
        assertEquals(OrderPaymentStatus.PROCESSING, order.paymentStatus)
        assertEquals("pi_order", order.paymentIntentId)
        assertNull(order.paidAt)
        assertNull(order.cancelledAt)
        verifyNoInteractions(orderItemRepository, productVariantRepository)
        assertNoOrderEvents()

        processWebhook(webhook("evt_success", "checkout.session.async_payment_succeeded", checkoutSession()))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        verify(productVariantRepository).incrementSales(18, 2)
        verify(productVariantRepository, never()).restock(18, 2)
    }

    @Test
    fun `delayed payment failure closes the order and releases stock only once`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)
        processWebhook(
            webhook("evt_processing", "checkout.session.completed", checkoutSession(paymentStatus = "unpaid")),
        )

        repeat(2) { index ->
            processWebhook(
                webhook("evt_failure_$index", "checkout.session.async_payment_failed", checkoutSession(
                    paymentStatus = "unpaid", intentStatus = "requires_payment_method",
                )),
            )
        }
        processWebhook(
            webhook("evt_expired", "checkout.session.expired", checkoutSession(paymentStatus = "unpaid")),
        )

        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.CANCELLED, order.paymentStatus)
        assertEquals("PROVIDER_PAYMENT_FAILED_OR_EXPIRED", order.cancelReason)
        assertEquals(clock.instant(), order.cancelledAt)
        assertFalse(order.paymentCancellationPending)
        assertNull(order.paidAt)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository, never()).incrementSales(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "CANCELLED", "{\"orderId\":10}")
    }

    @Test
    fun `timeout winning over paid webhook preserves cancellation and schedules refund once`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)
        processWebhook(
            webhook("evt_expired", "checkout.session.expired", checkoutSession(
                paymentStatus = "unpaid", sessionStatus = "expired", intentStatus = "canceled",
            )),
        )

        processWebhook(webhook("evt_paid", "checkout.session.async_payment_succeeded", checkoutSession()))
        processWebhook(webhook("evt_paid_again", "checkout.session.completed", checkoutSession()))

        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertTrue(order.paymentCancellationPending)
        assertNotNull(order.refundAttemptKey)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository, never()).incrementSales(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "TIMEOUT", "{\"orderId\":10}")
        verify(eventPublisher).publishInTx("ORDER", 10, "CANCELLED", "{\"orderId\":10}")
        assertEquals(listOf(order.refundAttemptKey), refundJobKeys("PAYMENT_CONFLICT_REFUND"))
    }

    @Test
    fun `deleted order late payment queues compensation without resurrecting order or stock`() {
        val order = pendingOrder().apply {
            status = OrderStatus.DELETED
            paymentStatus = OrderPaymentStatus.CANCELLED
            deletedPreviousStatus = OrderStatus.CANCELLED
        }
        bindOrder(order)

        processWebhook(webhook("evt_deleted_paid", "checkout.session.async_payment_succeeded", checkoutSession()))
        val attemptKey = assertNotNull(order.refundAttemptKey)
        processWebhook(webhook("evt_deleted_completed", "checkout.session.completed", checkoutSession()))

        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals(OrderStatus.DELETED, order.refundPreviousStatus)
        assertEquals(attemptKey, order.refundAttemptKey)
        assertEquals("pi_order", order.paymentIntentId)
        assertTrue(order.paymentCancellationPending)
        verifyNoInteractions(orderItemRepository, productVariantRepository, coordinator)
        assertEquals(listOf(order.refundAttemptKey), refundJobKeys("PAYMENT_CONFLICT_REFUND"))
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["SHIPPED", "DELIVERED", "COMPLETED"])
    fun `deleted fulfilled paid order ignores duplicate successful payment without refunding`(previous: OrderStatus) {
        val order = paidOrder().apply {
            status = OrderStatus.DELETED
            deletedPreviousStatus = previous
        }
        bindOrder(order)

        processWebhook(webhook("evt_deleted_completed", "checkout.session.completed", checkoutSession()))
        processWebhook(
            webhook("evt_deleted_async_paid", "checkout.session.async_payment_succeeded", checkoutSession()),
        )

        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(previous, order.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertEquals(clock.instant().minusSeconds(600), order.paidAt)
        assertFalse(order.paymentCancellationPending)
        assertNull(order.refundAttemptKey)
        assertNull(order.stripeRefundId)
        assertNull(order.refundRequestedAt)
        verifyNoInteractions(orderItemRepository, productVariantRepository, coordinator)
        assertNoOrderEvents()
    }

    @Test
    fun `checkout with another PaymentIntent cannot change the order or inventory`() {
        val order = pendingOrder().apply { paymentIntentId = "pi_original" }
        bindOrder(order)

        assertFailsWith<IllegalStateException> {
            processWebhook(webhook("evt_wrong_intent", "checkout.session.completed", checkoutSession()))
        }

        assertEquals("pi_original", order.paymentIntentId)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
        verifyNoInteractions(orderItemRepository, productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `requested refund submits its stable attempt key and outbox replay does not submit twice`() {
        val order = refundingOrder()
        bindOrder(order)
        val pending = refundDetails("re_current", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(emptyList(), listOf(pending))
        `when`(coordinator.refund("pi_order", requireNotNull(order.refundAttemptKey))).thenReturn(stripeRefund("re_current"))

        service.reconcileRequestedRefund(10)
        service.reconcileRequestedRefund(10)

        assertEquals("re_current", order.stripeRefundId)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        verify(coordinator).refund("pi_order", "attempt-new-uuid")
        verifyNoInteractions(productVariantRepository)
        assertEquals(listOf("re_current"), refundNoticeIds("REFUND_REQUESTED_NOTICE"))
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["REFUNDING", "CANCELLED", "DELETED"])
    fun `queued refund captures current attempt and a stale job leaves it untouched`(status: OrderStatus) {
        val order = refundingOrder().apply { this.status = status }
        bindOrder(order)
        val attemptKey = requireNotNull(order.refundAttemptKey)
        val conflict = status != OrderStatus.REFUNDING

        service.requestRefund(order)
        val eventType = if (conflict) "PAYMENT_CONFLICT_REFUND" else "PAYMENT_REFUND_REQUESTED"
        assertEquals(listOf(attemptKey), refundJobKeys(eventType))

        if (conflict) service.reconcileConflictRefund(10, "superseded-attempt")
        else service.reconcileRequestedRefund(10, "superseded-attempt")

        assertNull(order.stripeRefundId)
        assertEquals(attemptKey, order.refundAttemptKey)
        assertEquals(0L, order.paymentRevision)
        verify(orderRepository).lockById(10)
        verify(stripeService, never()).listPaymentRefunds("pi_order")
        verifyNoInteractions(coordinator)

        val current = refundDetails("re_new_job", PaymentRefundStatus.PENDING, attemptKey = attemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(emptyList(), listOf(current))
        `when`(coordinator.refund("pi_order", attemptKey)).thenReturn(stripeRefund("re_new_job"))

        if (conflict) service.reconcileConflictRefund(10, attemptKey)
        else service.reconcileRequestedRefund(10, attemptKey)

        assertEquals("re_new_job", order.stripeRefundId)
        verify(coordinator).refund("pi_order", attemptKey)
    }

    @Test
    fun `requested refund resolves and stores PaymentIntent from Checkout Session`() {
        val order = refundingOrder().apply { paymentIntentId = null }
        bindOrder(order)
        `when`(stripeService.retrieveCheckoutSession("cs_order")).thenReturn(
            StripeCheckoutSession("cs_order", "pi_order", null, "complete", null, "paid"),
        )
        val pending = refundDetails("re_current", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(emptyList(), listOf(pending))
        `when`(coordinator.refund("pi_order", "attempt-new-uuid")).thenReturn(stripeRefund("re_current"))

        service.reconcileRequestedRefund(10)

        assertEquals("pi_order", order.paymentIntentId)
        assertEquals("re_current", order.stripeRefundId)
        verify(coordinator).refund("pi_order", "attempt-new-uuid")
    }

    @Test
    fun `current attempt found by metadata is adopted without resubmitting to Stripe`() {
        val order = refundingOrder()
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_already_created", PaymentRefundStatus.PROCESSING, attemptKey = order.refundAttemptKey)),
        )

        service.reconcileRequestedRefund(10)
        service.reconcileRequestedRefund(10)

        assertEquals("re_already_created", order.stripeRefundId)
        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals(listOf("re_already_created"), refundNoticeIds("REFUND_REQUESTED_NOTICE"))
        verifyNoInteractions(coordinator, productVariantRepository)
    }

    @Test
    fun `old failed and stale pending events cannot occupy or revert a new unsubmitted attempt`() {
        val order = refundingOrder()
        bindOrder(order)
        val oldFailed = refundDetails("re_old", PaymentRefundStatus.FAILED, attemptKey = "attempt-old-uuid")
        val current = refundDetails("re_current", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(oldFailed), listOf(oldFailed), listOf(oldFailed), listOf(oldFailed, current),
        )
        `when`(coordinator.refund("pi_order", "attempt-new-uuid")).thenReturn(stripeRefund("re_current"))

        processWebhook(webhook("evt_old_failed", "refund.failed", stripeRefund("re_old", "failed")))
        processWebhook(webhook("evt_old_pending", "refund.updated", stripeRefund("re_old", "pending")))

        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        assertNull(order.stripeRefundId)

        service.reconcileRequestedRefund(10)

        assertEquals("re_current", order.stripeRefundId)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        verify(coordinator).refund("pi_order", "attempt-new-uuid")
        verifyNoInteractions(productVariantRepository)
        assertEquals(listOf("re_current"), refundNoticeIds("REFUND_REQUESTED_NOTICE"))
    }

    @Test
    fun `unrelated live pending refund does not bind a new attempt and submission resumes after it fails`() {
        val order = refundingOrder()
        bindOrder(order)
        val oldPending = refundDetails("re_old", PaymentRefundStatus.PENDING, attemptKey = "attempt-old-uuid")
        val oldFailed = refundDetails("re_old", PaymentRefundStatus.FAILED, attemptKey = "attempt-old-uuid")
        val current = refundDetails("re_current", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(oldPending), listOf(oldPending), listOf(oldFailed), listOf(oldFailed, current),
        )
        `when`(coordinator.refund("pi_order", "attempt-new-uuid")).thenReturn(stripeRefund("re_current"))

        processWebhook(webhook("evt_old_pending", "refund.created", stripeRefund("re_old", "pending")))
        assertNull(order.stripeRefundId)
        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)

        assertFailsWith<PaymentOperationBusyException> { service.reconcileRequestedRefund(10) }
        assertNull(order.stripeRefundId)
        verifyNoInteractions(coordinator)

        service.reconcileRequestedRefund(10)

        assertEquals("re_current", order.stripeRefundId)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        verify(coordinator).refund("pi_order", "attempt-new-uuid")
    }

    @Test
    fun `old refund created cannot bind a legacy attempt before its first submission`() {
        val order = refundingOrder().apply { refundAttemptKey = null }
        val attemptKey = order.orderNo + ":requested-refund:" + order.refundRequestedAt
        bindOrder(order)
        val oldPending = refundDetails("re_old", PaymentRefundStatus.PENDING, attemptKey = "old-attempt")
        val oldFailed = refundDetails("re_old", PaymentRefundStatus.FAILED, attemptKey = "old-attempt")
        val current = refundDetails("re_legacy_current", PaymentRefundStatus.PENDING, attemptKey = attemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(oldPending), listOf(oldFailed), listOf(oldFailed, current),
        )
        `when`(coordinator.refund("pi_order", attemptKey)).thenReturn(stripeRefund("re_legacy_current"))

        processWebhook(webhook("evt_old_before_legacy", "refund.created", stripeRefund("re_old")))

        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertNull(order.stripeRefundId)

        service.reconcileRequestedRefund(10)

        assertEquals(attemptKey, order.refundAttemptKey)
        assertEquals("re_legacy_current", order.stripeRefundId)
        verify(coordinator).refund("pi_order", attemptKey)
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["PAID", "SHIPPED", "DELIVERED", "COMPLETED"])
    fun `current refund failure restores the exact previous fulfillment state`(previous: OrderStatus) {
        val order = refundingOrder(previous).apply { stripeRefundId = "re_current" }
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_current", PaymentRefundStatus.FAILED, attemptKey = order.refundAttemptKey)),
        )

        processWebhook(webhook("evt_current_failed", "refund.failed", stripeRefund("re_current", "failed")))

        assertEquals(previous, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        assertEquals("re_current", order.stripeRefundId)
        assertNull(order.refundedAt)
        verifyNoInteractions(orderItemRepository, productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `failed legacy refund restores delivered order from its recorded delivery`() {
        val order = refundingOrder(OrderStatus.DELIVERED).apply {
            refundPreviousStatus = null
            refundPreviousPaymentStatus = null
            refundAttemptKey = null
            stripeRefundId = "re_legacy"
        }
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_legacy", PaymentRefundStatus.FAILED)),
        )

        processWebhook(webhook("evt_legacy_failed", "refund.failed", stripeRefund("re_legacy", "failed")))

        assertEquals(OrderStatus.DELIVERED, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertEquals("re_legacy", order.stripeRefundId)
        assertNotNull(order.deliveredAt)
        verifyNoInteractions(orderItemRepository, productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `failed current refund preserves previously successful partial refunds`() {
        val order = refundingOrder(OrderStatus.SHIPPED).apply {
            stripeRefundId = "re_current"
            refundPreviousPaymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
            refundedAmount = BigDecimal("10.00")
        }
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(
                refundDetails("re_partial", PaymentRefundStatus.SUCCEEDED, "10.00"),
                refundDetails("re_current", PaymentRefundStatus.FAILED, "19.99", order.refundAttemptKey),
            ),
        )

        val result = service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderStatus.SHIPPED, result.orderStatus)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, result.paymentStatus)
        assertEquals(BigDecimal("10.00"), order.refundedAmount)
        assertNull(result.providerRefundStatus)
        assertEquals(PaymentRefundStatus.FAILED.name, result.refunds.single { it.stripeRefundId == "re_current" }.providerRefundStatus)
        verifyNoInteractions(productVariantRepository)
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["CANCELLED", "DELETED"])
    fun `failed cancellation compensation retains failed status and attempt until explicit retry`(closed: OrderStatus) {
        val order = refundingOrder(closed).apply {
            status = closed
            stripeRefundId = "re_failed"
            paymentCancellationPending = true
        }
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_failed", PaymentRefundStatus.FAILED, attemptKey = order.refundAttemptKey)),
        )

        processWebhook(webhook("evt_failed", "refund.failed", stripeRefund("re_failed", "failed")))
        service.reconcileCancellation(10)
        service.reconcileConflictRefund(10)

        assertEquals(closed, order.status)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, order.paymentStatus)
        assertEquals("attempt-new-uuid", order.refundAttemptKey)
        assertEquals("re_failed", order.stripeRefundId)
        assertTrue(order.paymentCancellationPending)
        verifyNoInteractions(coordinator, productVariantRepository)

        // 管理员业务入口已授权重试后，支付消费者必须沿用新的申请标识。
        order.refundAttemptKey = "attempt-admin-retry-uuid"
        order.stripeRefundId = null
        order.paymentStatus = OrderPaymentStatus.REFUNDING
        val failed = refundDetails("re_failed", PaymentRefundStatus.FAILED, attemptKey = "attempt-new-uuid")
        val retry = refundDetails("re_retry", PaymentRefundStatus.PROCESSING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(listOf(failed), listOf(failed, retry))
        `when`(coordinator.refund("pi_order", "attempt-admin-retry-uuid")).thenReturn(stripeRefund("re_retry"))

        service.reconcileConflictRefund(10)

        assertEquals(closed, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals("re_retry", order.stripeRefundId)
        assertEquals("attempt-admin-retry-uuid", order.refundAttemptKey)
        verify(coordinator).refund("pi_order", "attempt-admin-retry-uuid")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `cancellation and conflict compensation share one stable refund without duplicate submission`(delayed: Boolean) {
        val order = pendingOrder().apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.CANCELLED
            paymentIntentId = "pi_order"
            stripeCheckoutSessionId = "cs_order"
            refundAttemptKey = "attempt-cancellation-uuid"
        }
        bindOrder(order)
        checkoutSession()
        val pending = refundDetails("re_cancelled", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        val firstObservation = if (delayed) emptyList() else listOf(pending)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            emptyList(), firstObservation, firstObservation, listOf(pending),
        )
        `when`(coordinator.cancelOrRefund("cs_order", "pi_order", "attempt-cancellation-uuid"))
            .thenReturn(stripeRefund("re_cancelled"))

        service.reconcileCancellation(10)
        service.reconcileConflictRefund(10)

        val expectedNoticeIds = listOf("re_cancelled")
        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals("attempt-cancellation-uuid", order.refundAttemptKey)
        assertEquals("re_cancelled", order.stripeRefundId)
        assertTrue(order.paymentCancellationPending)
        assertEquals(if (delayed) emptyList() else expectedNoticeIds, refundNoticeIds("REFUND_REQUESTED_NOTICE"))
        assertEquals(!delayed, order.refundRequestedAt != null)

        service.reconcilePayment(10)
        service.reconcileCancellation(10)
        service.reconcileConflictRefund(10)

        assertEquals("re_cancelled", order.stripeRefundId)
        assertNotNull(order.refundRequestedAt)
        assertEquals(expectedNoticeIds, refundNoticeIds("REFUND_REQUESTED_NOTICE"))
        verify(coordinator).cancelOrRefund("cs_order", "pi_order", "attempt-cancellation-uuid")
        verify(coordinator, never()).refund("pi_order", "attempt-cancellation-uuid")
    }

    @Test
    fun `a prebound cancellation refund requires matching metadata and keeps its existing notice`() {
        val order = refundingOrder(OrderStatus.CANCELLED).apply {
            status = OrderStatus.CANCELLED
            paymentCancellationPending = true
            stripeRefundId = "re_prebound"
            refundRequestedAt = null
        }
        bindOrder(order)
        val pending = refundDetails("re_prebound", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        val wrongAttempt = pending.copy(attemptKey = "attempt-from-another-refund")
        val differentRefund = refundDetails("re_unrelated", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(differentRefund), listOf(wrongAttempt), listOf(pending),
        )
        `when`(outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "REFUND_REQUESTED_NOTICE"))
            .thenReturn(listOf(OutboxEvent(payload = """{"refund":{"providerRefundId":"re_prebound"}}""")))

        service.reconcileConflictRefund(10)
        assertEquals("re_prebound", order.stripeRefundId)
        assertNull(order.refundRequestedAt)
        assertFailsWith<IllegalStateException> { service.reconcileConflictRefund(10) }
        assertNull(order.refundRequestedAt)

        service.reconcileConflictRefund(10)
        service.reconcileConflictRefund(10)

        assertEquals("re_prebound", order.stripeRefundId)
        assertNotNull(order.refundRequestedAt)
        assertTrue(refundNoticeIds("REFUND_REQUESTED_NOTICE").isEmpty())
        verify(outboxRepository, times(2)).findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", 10, "REFUND_REQUESTED_NOTICE")
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `processing cancellation remains retryable when coordinator reports payment still busy`() {
        val order = pendingOrder().apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.CANCELLED
            paymentIntentId = "pi_order"
            stripeCheckoutSessionId = "cs_order"
            paymentCancellationPending = true
            refundAttemptKey = "attempt-cancellation-uuid"
        }
        bindOrder(order)
        `when`(stripeService.retrieveCheckoutSession("cs_order")).thenReturn(
            StripeCheckoutSession("cs_order", "pi_order", null, "complete", null, "unpaid"),
        )
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(emptyList())
        `when`(coordinator.cancelOrRefund("cs_order", "pi_order", "attempt-cancellation-uuid"))
            .thenThrow(PaymentOperationBusyException("pi_order"))

        repeat(2) {
            assertFailsWith<PaymentOperationBusyException> { service.reconcileCancellation(10) }
        }

        assertEquals(OrderStatus.CANCELLED, order.status)
        assertEquals(OrderPaymentStatus.CANCELLED, order.paymentStatus)
        assertEquals("attempt-cancellation-uuid", order.refundAttemptKey)
        assertTrue(order.paymentCancellationPending)
        assertNull(order.stripeRefundId)
        verify(coordinator, times(2)).cancelOrRefund("cs_order", "pi_order", "attempt-cancellation-uuid")
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `stale failed webhook uses live successful refund and applies inventory once`() {
        val order = refundingOrder().apply { stripeRefundId = "re_current" }
        bindOrder(order)
        stubInventory(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_current", PaymentRefundStatus.SUCCEEDED, attemptKey = order.refundAttemptKey)),
        )

        processWebhook(webhook("evt_old_failed", "refund.failed", stripeRefund("re_current", "failed")))
        processWebhook(webhook("evt_success", "refund.updated", stripeRefund("re_current", "succeeded")))
        service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderStatus.REFUNDED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        assertEquals(BigDecimal("29.99"), order.refundedAmount)
        assertEquals(LocalDateTime.now(clock), order.refundedAt)
        assertFalse(order.paymentCancellationPending)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "REFUNDED", "{\"orderId\":10}")
        assertEquals(listOf("re_current"), refundNoticeIds("REFUND_CONFIRMED"))
    }

    @Test
    fun `stale succeeded webhook cannot finish a currently failed refund`() {
        val order = refundingOrder(OrderStatus.DELIVERED).apply { stripeRefundId = "re_current" }
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_current", PaymentRefundStatus.FAILED, attemptKey = order.refundAttemptKey)),
        )

        processWebhook(webhook("evt_stale_success", "refund.updated", stripeRefund("re_current", "succeeded")))

        assertEquals(OrderStatus.DELIVERED, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertEquals(BigDecimal.ZERO, order.refundedAmount)
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `refund event absent from Stripe query is retryable without changing order`() {
        val order = refundingOrder()
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(emptyList())

        assertFailsWith<IllegalStateException> {
            processWebhook(webhook("evt_not_queryable", "refund.created", stripeRefund("re_missing", "pending")))
        }

        assertEquals(OrderStatus.REFUNDING, order.status)
        assertNull(order.stripeRefundId)
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `Dashboard full refund completes a paid order without a local refund request`() {
        val order = paidOrder()
        bindOrder(order)
        stubInventory(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_dashboard", PaymentRefundStatus.SUCCEEDED)),
        )

        processWebhook(webhook("evt_dashboard_full", "refund.updated", stripeRefund("re_dashboard", "succeeded")))
        processWebhook(webhook("evt_dashboard_duplicate", "refund.updated", stripeRefund("re_dashboard", "succeeded")))

        assertEquals(OrderStatus.REFUNDED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        assertEquals(BigDecimal("29.99"), order.refundedAmount)
        assertEquals("re_dashboard", order.stripeRefundId)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        assertEquals(listOf("re_dashboard"), refundNoticeIds("REFUND_CONFIRMED"))
        verify(eventPublisher).publishInTx("ORDER", 10, "REFUNDED", "{\"orderId\":10}")
        verifyNoInteractions(coordinator)
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["SHIPPED", "DELIVERED", "COMPLETED"])
    fun `full refund of fulfilled order never automatically returns physical stock`(previous: OrderStatus) {
        val order = refundingOrder(previous).apply { stripeRefundId = "re_current" }
        bindOrder(order)
        stubInventory(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_current", PaymentRefundStatus.SUCCEEDED, attemptKey = order.refundAttemptKey)),
        )

        service.queryAdminRefundStatus(99, order.orderNo)
        service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderStatus.REFUNDED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        verify(productVariantRepository, never()).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "REFUNDED", "{\"orderId\":10}")
    }

    @Test
    fun `requires action payment is protected as processing before timeout can release stock`() {
        val order = pendingOrder()
        bindOrder(order)
        stubInventory(order)

        processWebhook(
            webhook(
                "evt_requires_action",
                "checkout.session.completed",
                checkoutSession(paymentStatus = "unpaid", sessionStatus = "open", intentStatus = "requires_action"),
            ),
        )

        assertEquals(OrderPaymentStatus.PROCESSING, order.paymentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
        verifyNoInteractions(productVariantRepository)
    }

    @Test
    fun `Dashboard partial refunds accumulate and restock exactly once when their sum reaches total`() {
        val order = paidOrder()
        bindOrder(order)
        stubInventory(order)
        val first = refundDetails("re_part_one", PaymentRefundStatus.SUCCEEDED, "10.00")
        val second = refundDetails("re_part_two", PaymentRefundStatus.SUCCEEDED, "19.99")
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(listOf(first))

        processWebhook(webhook("evt_partial", "refund.updated", stripeRefund("re_part_one", "succeeded")))
        val partial = service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderStatus.PAID, partial.orderStatus)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, partial.paymentStatus)
        assertEquals(false, partial.amountMatchesOrder)
        assertEquals(BigDecimal("10.00"), order.refundedAmount)
        verifyNoInteractions(productVariantRepository)

        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(listOf(second, first))
        processWebhook(webhook("evt_final_partial", "refund.updated", stripeRefund("re_part_two", "succeeded")))
        processWebhook(webhook("evt_old_partial", "refund.updated", stripeRefund("re_part_one", "succeeded")))
        service.queryAdminRefundStatus(99, order.orderNo)

        assertEquals(OrderStatus.REFUNDED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        assertEquals(BigDecimal("29.99"), order.refundedAmount)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository).decrementSales(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "REFUNDED", "{\"orderId\":10}")
        assertEquals(listOf("re_part_one", "re_part_two"), refundNoticeIds("REFUND_CONFIRMED"))
    }

    @ParameterizedTest
    @EnumSource(PaymentRefundStatus::class, names = ["PENDING", "PROCESSING", "UNKNOWN"])
    fun `Dashboard refund in flight blocks fulfillment and failure restores paid state`(pending: PaymentRefundStatus) {
        val order = paidOrder()
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_dashboard", pending)),
            listOf(refundDetails("re_dashboard", PaymentRefundStatus.FAILED)),
        )

        processWebhook(webhook("evt_dashboard_pending", "refund.created", stripeRefund("re_dashboard", "pending")))

        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals(OrderStatus.PAID, order.refundPreviousStatus)
        assertEquals("re_dashboard", order.stripeRefundId)
        assertEquals(BigDecimal.ZERO, order.refundedAmount)

        processWebhook(webhook("evt_dashboard_failed", "refund.failed", stripeRefund("re_dashboard", "failed")))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `untracked Dashboard failure does not change a paid order`() {
        val order = paidOrder()
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_failed_external", PaymentRefundStatus.FAILED)),
        )

        processWebhook(webhook("evt_external_failed", "refund.failed", stripeRefund("re_failed_external", "failed")))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertNull(order.stripeRefundId)
        assertEquals(BigDecimal.ZERO, order.refundedAmount)
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `another Dashboard refund still in flight prevents restoring fulfillment after current failure`() {
        val order = refundingOrder().apply { stripeRefundId = "re_current" }
        bindOrder(order)
        val failed = refundDetails("re_current", PaymentRefundStatus.FAILED, attemptKey = order.refundAttemptKey)
        val external = refundDetails("re_dashboard", PaymentRefundStatus.PENDING, "5.00")
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(listOf(failed, external))

        processWebhook(webhook("evt_current_failed", "refund.failed", stripeRefund("re_current", "failed")))

        assertEquals(OrderStatus.REFUNDING, order.status)
        assertEquals(OrderPaymentStatus.REFUNDING, order.paymentStatus)
        assertEquals("re_dashboard", order.stripeRefundId)
        assertEquals(OrderStatus.PAID, order.refundPreviousStatus)
        verifyNoInteractions(productVariantRepository, coordinator)
        assertNoOrderEvents()
    }

    @Test
    fun `partial refund before paid webhook records collection once without restocking`() {
        checkoutSession()
        val order = pendingOrder().apply { paymentIntentId = "pi_order" }
        bindOrder(order)
        stubInventory(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_partial", PaymentRefundStatus.SUCCEEDED, "10.00")),
        )

        processWebhook(webhook("evt_refund_first", "refund.updated", stripeRefund("re_partial", "succeeded")))
        processWebhook(webhook("evt_paid_late", "checkout.session.completed", checkoutSession()))

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, order.paymentStatus)
        assertEquals(BigDecimal("10.00"), order.refundedAmount)
        assertNotNull(order.paidAt)
        verify(productVariantRepository).incrementSales(18, 2)
        verify(productVariantRepository, never()).restock(18, 2)
        verify(eventPublisher).publishInTx("ORDER", 10, "PAID", "{\"orderId\":10}")
    }

    @Test
    fun `full refund before paid webhook releases reservation without decrementing unrecorded sales`() {
        checkoutSession()
        val order = pendingOrder().apply { paymentIntentId = "pi_order" }
        bindOrder(order)
        stubInventory(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_full", PaymentRefundStatus.SUCCEEDED)),
        )

        processWebhook(webhook("evt_refund_first", "refund.updated", stripeRefund("re_full", "succeeded")))
        processWebhook(webhook("evt_paid_late", "checkout.session.completed", checkoutSession()))

        assertEquals(OrderStatus.REFUNDED, order.status)
        assertEquals(OrderPaymentStatus.REFUNDED, order.paymentStatus)
        verify(productVariantRepository).restock(18, 2)
        verify(productVariantRepository, never()).incrementSales(18, 2)
        verify(productVariantRepository, never()).decrementSales(18, 2)
        verify(eventPublisher, never()).publishInTx("ORDER", 10, "PAID", "{\"orderId\":10}")
    }

    @Test
    fun `full refund after partial shipment restocks only unshipped order lines`() {
        val order = paidOrder()
        bindOrder(order)
        val shippedItem = OrderItem(
            id = 1,
            order = order,
            productId = 180,
            variantId = 18,
            sku = "SHIPPED-18",
            quantity = 2,
        )
        val unshippedItem = OrderItem(
            id = 2,
            order = order,
            productId = 181,
            variantId = 19,
            sku = "UNSHIPPED-19",
            quantity = 1,
        )
        val shipment = Shipment(id = 30, orderId = 10, status = ShipmentStatus.IN_TRANSIT)
        val shipmentItem = ShipmentItem(
            id = 31,
            shipment = shipment,
            orderItemId = 1,
            orderItemSnapshot = "shipped",
            quantity = 2,
        )
        `when`(orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(10))
            .thenReturn(listOf(shippedItem, unshippedItem))
        `when`(shipmentRepository.lockAllByOrderId(10)).thenReturn(listOf(shipment))
        `when`(shipmentItemRepository.findAllByShipment_IdInOrderByShipment_IdAscIdAsc(listOf(30L)))
            .thenReturn(listOf(shipmentItem))
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_full", PaymentRefundStatus.SUCCEEDED)),
        )

        processWebhook(webhook("evt_partial_shipment_refund", "refund.updated", stripeRefund("re_full", "succeeded")))

        verify(productVariantRepository, never()).restock(18, 2)
        verify(productVariantRepository).restock(19, 1)
        verify(productVariantRepository).decrementSales(18, 2)
        verify(productVariantRepository).decrementSales(19, 1)
    }

    @Test
    fun `customer refund query enforces ownership and hides deleted orders`() {
        val order = refundingOrder()
        bindOrder(order)

        assertFailsWith<ForbiddenException> { service.queryCustomerRefundStatus(8, order.orderNo) }
        order.status = OrderStatus.DELETED
        assertFailsWith<OrderNotFoundException> { service.queryCustomerRefundStatus(7, order.orderNo) }

        verify(stripeService, never()).listPaymentRefunds("pi_order")
        verifyNoInteractions(productVariantRepository)
    }

    @Test
    fun `customer query synchronizes current refund found by attempt metadata`() {
        val order = refundingOrder()
        bindOrder(order)
        `when`(stripeService.listPaymentRefunds("pi_order")).thenReturn(
            listOf(refundDetails("re_current", PaymentRefundStatus.PENDING, attemptKey = order.refundAttemptKey)),
        )

        val result = service.queryCustomerRefundStatus(7, order.orderNo)

        assertEquals("re_current", result.stripeRefundId)
        assertEquals("PENDING", result.providerRefundStatus)
        assertEquals(OrderStatus.REFUNDING, result.orderStatus)
        assertEquals(OrderPaymentStatus.REFUNDING, result.paymentStatus)
        assertEquals(true, result.amountMatchesOrder)
        verifyNoInteractions(adminAccessService, coordinator, productVariantRepository)
    }

    @Test
    fun `admin query uses PaymentIntent and reports matching collected amount`() {
        val order = pendingOrder().apply {
            paymentIntentId = "pi_order"
            stripeCheckoutSessionId = "cs_order"
        }
        val transaction = PaymentTransaction(
            providerPaymentId = "pi_order",
            amount = PaymentAmount(BigDecimal("29.99"), "USD"),
            status = PaymentStatus.SUCCEEDED,
            rawStatus = "succeeded",
            amountReceived = PaymentAmount(BigDecimal("29.99"), "USD"),
        )
        `when`(orderRepository.findByOrderNo(order.orderNo)).thenReturn(order)
        `when`(stripeService.queryPayment(PaymentQueryRequest("pi_order"))).thenReturn(transaction)

        val result = service.queryAdminPaymentStatus(99, order.orderNo)

        assertEquals(AdminOrderPaymentQuerySource.PAYMENT_INTENT, result.querySource)
        assertEquals(PaymentStatus.SUCCEEDED, result.providerStatus)
        assertEquals(true, result.amountMatchesOrder)
        assertEquals("succeeded", result.paymentIntentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, result.orderStatus)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, result.paymentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, order.paymentStatus)
        verify(adminAccessService).requireAdmin(99)
        verify(stripeService).queryPayment(PaymentQueryRequest("pi_order"))
        verifyNoInteractions(productVariantRepository)
        assertNoOrderEvents()
    }

    @Test
    fun `admin query falls back to Checkout Session before a PaymentIntent exists`() {
        val order = pendingOrder().apply { stripeCheckoutSessionId = "cs_order" }
        val session = StripeCheckoutSession(
            id = "cs_order",
            paymentIntentId = null,
            url = "https://checkout.stripe.com/c/pay/cs_order",
            status = "open",
            expiresAt = Instant.parse("2026-07-28T08:30:00Z"),
            paymentStatus = "unpaid",
            amount = PaymentAmount(BigDecimal("29.99"), "USD"),
            collectionStatus = PaymentStatus.PENDING,
        )
        `when`(orderRepository.findByOrderNo(order.orderNo)).thenReturn(order)
        `when`(stripeService.retrieveCheckoutSession("cs_order")).thenReturn(session)

        val result = service.queryAdminPaymentStatus(99, order.orderNo)

        assertEquals(AdminOrderPaymentQuerySource.CHECKOUT_SESSION, result.querySource)
        assertEquals(PaymentStatus.PENDING, result.providerStatus)
        assertEquals("open", result.checkoutSessionStatus)
        assertEquals("unpaid", result.checkoutPaymentStatus)
        assertEquals(true, result.amountMatchesOrder)
    }

    @Test
    fun `admin query rejects an order without a Stripe payment reference`() {
        val order = pendingOrder()
        `when`(orderRepository.findByOrderNo(order.orderNo)).thenReturn(order)

        assertFailsWith<OrderStatusException> { service.queryAdminPaymentStatus(99, order.orderNo) }
    }

    private fun webhook(id: String, type: String, eventObject: StripeObject?): Event {
        val deserializer = mock(EventDataObjectDeserializer::class.java)
        `when`(deserializer.getObject()).thenReturn(Optional.ofNullable(eventObject))
        val record = StripeWebhookEvent(eventId = id, eventType = type)
        `when`(webhookRepository.claim(id, type)).thenReturn(1)
        `when`(webhookRepository.findById(id)).thenReturn(Optional.of(record))
        `when`(webhookRepository.lockByEventId(id)).thenReturn(record)
        return mock(Event::class.java).also { event ->
            `when`(event.id).thenReturn(id)
            `when`(event.type).thenReturn(type)
            `when`(event.apiVersion).thenReturn("2025-12-15.clover")
            `when`(event.dataObjectDeserializer).thenReturn(deserializer)
        }
    }

    private fun processWebhook(event: Event) {
        service.handleWebhookEvent(event)
        service.processWebhookEvent(event.id)
        assertNotNull(webhookRepository.findById(event.id).orElseThrow().processedAt)
    }

    private fun assertNoOrderEvents() {
        assertTrue(mockingDetails(eventPublisher).invocations.none { it.arguments[0] == "ORDER" })
    }

    private fun refundJobKeys(eventType: String) = mockingDetails(eventPublisher).invocations
        .filter { it.arguments[2] == eventType }
        .map {
            val payload = JsonMapper().readTree(it.getArgument<String>(3))
            assertEquals(10L, payload.get("orderId").asLong())
            payload.get("refundAttemptKey").asString()
        }

    private fun refundNoticeIds(eventType: String) = mockingDetails(eventPublisher).invocations
        .filter { it.arguments[2] == eventType }
        .map { PaymentRefundNoticeCodec.decode(it.getArgument<String>(3)).refund.providerRefundId }

    private fun checkoutSession(
        id: String = "cs_order",
        paymentIntentId: String = "pi_order",
        paymentStatus: String = "paid",
        sessionStatus: String = "complete",
        intentStatus: String = if (paymentStatus == "paid") "succeeded" else "processing",
    ): Session {
        val amount = PaymentAmount(BigDecimal("29.99"), "USD")
        val status = when (intentStatus) {
            "succeeded" -> PaymentStatus.SUCCEEDED
            "canceled" -> PaymentStatus.CANCELLED
            "processing" -> PaymentStatus.PROCESSING
            "requires_action" -> PaymentStatus.REQUIRES_ACTION
            else -> PaymentStatus.PENDING
        }
        `when`(stripeService.retrieveCheckoutSession(id)).thenReturn(
            StripeCheckoutSession(id, paymentIntentId, null, sessionStatus, null, paymentStatus, amount, status),
        )
        `when`(stripeService.queryPayment(PaymentQueryRequest(paymentIntentId))).thenReturn(
            PaymentTransaction(providerPaymentId = paymentIntentId, amount = amount, status = status, rawStatus = intentStatus,
                amountReceived = amount.takeIf { status == PaymentStatus.SUCCEEDED }),
        )
        return Session().apply {
            this.id = id
            paymentIntent = paymentIntentId
            this.paymentStatus = paymentStatus
        }
    }

    private fun stripeRefund(id: String, status: String = "pending"): Refund = Refund().also {
        it.id = id
        it.paymentIntent = "pi_order"
        it.status = status
        it.amount = 2999L
        it.currency = "usd"
    }

    private fun refundDetails(
        id: String,
        status: PaymentRefundStatus,
        amount: String = "29.99",
        attemptKey: String? = null,
    ) = StripeRefundDetails(
        PaymentRefund(
            providerRefundId = id,
            providerPaymentId = "pi_order",
            amount = PaymentAmount(BigDecimal(amount), "USD"),
            status = status,
        ),
        attemptKey,
    )

    private fun bindOrder(order: OrderEntity) {
        val orderId = requireNotNull(order.id)
        `when`(orderRepository.findById(orderId)).thenReturn(Optional.of(order))
        `when`(orderRepository.lockById(orderId)).thenReturn(order)
        `when`(orderRepository.findByOrderNo(order.orderNo)).thenReturn(order)
        order.stripeCheckoutSessionId = order.stripeCheckoutSessionId ?: "cs_order"
        `when`(orderRepository.findByStripeCheckoutSessionId(requireNotNull(order.stripeCheckoutSessionId))).thenReturn(order)
        `when`(orderRepository.findByPaymentIntentId("pi_order")).thenReturn(order)
    }

    private fun stubInventory(order: OrderEntity) {
        val item = OrderItem(id = 1, order = order, productId = 180, variantId = 18, sku = "REFUND-18", quantity = 2)
        `when`(orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(10)).thenReturn(listOf(item))
        `when`(productVariantRepository.incrementSales(18, 2)).thenReturn(1)
        `when`(productVariantRepository.restock(18, 2)).thenReturn(1)
        `when`(productVariantRepository.decrementSales(18, 2)).thenReturn(1)
    }

    private fun pendingOrder() = OrderEntity(
        id = 10,
        orderNo = "ORD-PAYMENT-1",
        customerId = 7,
        status = OrderStatus.PENDING_PAYMENT,
        itemsSubtotal = BigDecimal("29.99"),
        totalAmount = BigDecimal("29.99"),
    )

    private fun paidOrder() = pendingOrder().apply {
        status = OrderStatus.PAID
        paymentStatus = OrderPaymentStatus.PAID
        paymentIntentId = "pi_order"
        stripeCheckoutSessionId = "cs_order"
        paidAt = clock.instant().minusSeconds(600)
    }

    private fun refundingOrder(previous: OrderStatus = OrderStatus.PAID) = paidOrder().apply {
        status = OrderStatus.REFUNDING
        paymentStatus = OrderPaymentStatus.REFUNDING
        refundPreviousStatus = previous
        refundPreviousPaymentStatus = OrderPaymentStatus.PAID
        refundAttemptKey = "attempt-new-uuid"
        refundRequestedAt = LocalDateTime.now(clock)
        if (previous in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
            shippedAt = clock.instant().minusSeconds(300)
        }
        if (previous in setOf(OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
            deliveredAt = clock.instant().minusSeconds(100)
        }
    }
}
