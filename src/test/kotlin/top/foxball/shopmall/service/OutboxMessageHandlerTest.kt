package top.foxball.shopmall.service

import org.mockito.Mockito.mock
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.impl.OutboxMessageHandler
import top.foxball.shopmall.service.impl.ShipmentDeliveryFailure
import top.foxball.shopmall.service.impl.ShipmentDispatchNotification
import top.foxball.shopmall.service.impl.ShipmentOutboxLease
import top.foxball.shopmall.service.impl.ShipmentOutboxProcessor
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.stripe.StripeService
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.shared.PaymentOperationBusyException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxMessageHandlerTest {
    private val repository = mock(OutboxEventRepository::class.java)
    private val orderRepository = mock(OrderRepository::class.java)
    private val paymentService = mock(OrderPaymentService::class.java)
    private val orderMailService = mock(OrderMailService::class.java)
    private val shipmentOutboxProcessor = mock(ShipmentOutboxProcessor::class.java)
    private val shipmentDispatchNotification = mock(ShipmentDispatchNotification::class.java)
    private val stripeService = mock(StripeService::class.java)
    private val transactionManager = object : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus =
            SimpleTransactionStatus()

        override fun commit(status: TransactionStatus) = Unit

        override fun rollback(status: TransactionStatus) = Unit
    }
    private val clock = Clock.fixed(Instant.parse("2026-07-25T08:00:00Z"), ZoneOffset.UTC)
    private val handler = OutboxMessageHandler(
        repository,
        orderRepository,
        paymentService,
        orderMailService,
        shipmentOutboxProcessor,
        shipmentDispatchNotification,
        stripeService,
        OrderProperties(outboxMaxAttempts = 2),
        clock,
        transactionManager,
    )

    @Test
    fun `paid order receipt is resolved before email and outbox acknowledgement`() {
        val event = storedEvent(4, 19, "PAID")
        val order = OrderEntity(
            id = 19,
            orderNo = "ORDER-19",
            status = OrderStatus.PAID,
            paymentIntentId = "pi_order_19",
        )
        `when`(repository.findById(4)).thenReturn(Optional.of(event))
        `when`(orderRepository.findById(19)).thenReturn(Optional.of(order))
        `when`(stripeService.retrievePaymentReceiptUrl("pi_order_19"))
            .thenReturn("https://pay.stripe.com/receipts/payment-19")

        handler.handle(4, "ORDER", 19, "PAID")

        verify(stripeService).retrievePaymentReceiptUrl("pi_order_19")
        verify(orderMailService).sendPaymentConfirmation(
            19,
            "https://pay.stripe.com/receipts/payment-19",
        )
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `paid order receipt failure leaves outbox unacknowledged`() {
        val event = storedEvent(9, 22, "PAID")
        val order = OrderEntity(
            id = 22,
            orderNo = "ORDER-22",
            status = OrderStatus.PAID,
            paymentIntentId = "pi_order_22",
        )
        `when`(repository.findById(9)).thenReturn(Optional.of(event))
        `when`(orderRepository.findById(22)).thenReturn(Optional.of(order))
        `when`(stripeService.retrievePaymentReceiptUrl("pi_order_22"))
            .thenThrow(IllegalStateException("receipt unavailable"))

        assertFailsWith<IllegalStateException> {
            handler.handle(9, "ORDER", 22, "PAID")
        }

        verify(orderMailService, never()).sendPaymentConfirmation(
            22,
            "https://pay.stripe.com/receipts/payment-22",
        )
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `paid order email failure leaves outbox unacknowledged`() {
        val event = storedEvent(11, 24, "PAID")
        val order = OrderEntity(
            id = 24,
            orderNo = "ORDER-24",
            status = OrderStatus.PAID,
            paymentIntentId = "pi_order_24",
        )
        val receiptUrl = "https://pay.stripe.com/receipts/payment-24"
        `when`(repository.findById(11)).thenReturn(Optional.of(event))
        `when`(orderRepository.findById(24)).thenReturn(Optional.of(order))
        `when`(stripeService.retrievePaymentReceiptUrl("pi_order_24")).thenReturn(receiptUrl)
        doThrow(IllegalStateException("SMTP unavailable"))
            .`when`(orderMailService).sendPaymentConfirmation(24, receiptUrl)

        assertFailsWith<IllegalStateException> {
            handler.handle(11, "ORDER", 24, "PAID")
        }

        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `paid outbox without a PaymentIntent sends confirmation without receipt and is acknowledged`() {
        val event = storedEvent(10, 23, "PAID")
        val order = OrderEntity(
            id = 23,
            orderNo = "ORDER-23",
            status = OrderStatus.PAID,
        )
        `when`(repository.findById(10)).thenReturn(Optional.of(event))
        `when`(orderRepository.findById(23)).thenReturn(Optional.of(order))

        handler.handle(10, "ORDER", 23, "PAID")

        verify(stripeService, never()).retrievePaymentReceiptUrl(org.mockito.ArgumentMatchers.anyString())
        verify(orderMailService).sendPaymentConfirmation(23, null)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `paid outbox resolves and stores PaymentIntent from Checkout Session`() {
        val event = storedEvent(12, 25, "PAID")
        val order = OrderEntity(
            id = 25,
            orderNo = "ORDER-25",
            status = OrderStatus.PAID,
            stripeCheckoutSessionId = "cs_order_25",
        )
        val receiptUrl = "https://pay.stripe.com/receipts/payment-25"
        `when`(repository.findById(12)).thenReturn(Optional.of(event))
        `when`(orderRepository.findById(25)).thenReturn(Optional.of(order))
        `when`(stripeService.retrieveCheckoutSession("cs_order_25")).thenReturn(
            StripeCheckoutSession(
                id = "cs_order_25",
                paymentIntentId = "pi_order_25",
                url = null,
                status = "complete",
                expiresAt = null,
                paymentStatus = "paid",
                collectionStatus = PaymentStatus.SUCCEEDED,
            ),
        )
        `when`(stripeService.retrievePaymentReceiptUrl("pi_order_25")).thenReturn(receiptUrl)

        handler.handle(12, "ORDER", 25, "PAID")

        verify(orderRepository).attachPaymentIntentToStripeCheckoutSession("cs_order_25", "pi_order_25")
        verify(orderMailService).sendPaymentConfirmation(25, receiptUrl)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `payment compensation is acknowledged only after payment handler succeeds`() {
        val event = storedEvent(5, 20, "PAYMENT_CANCEL_OR_REFUND")
        `when`(repository.findById(5)).thenReturn(Optional.of(event))

        handler.handle(5, "ORDER", 20, "PAYMENT_CANCEL_OR_REFUND")

        verify(paymentService).reconcileCancellation(20)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `payment compensation remains retryable when coordinator lock is busy`() {
        val event = storedEvent(8, 21, "PAYMENT_CANCEL_OR_REFUND")
        `when`(repository.findById(8)).thenReturn(Optional.of(event))
        doThrow(PaymentOperationBusyException("pi_locked"))
            .`when`(paymentService).reconcileCancellation(21)

        assertFailsWith<PaymentOperationBusyException> {
            handler.handle(8, "ORDER", 21, "PAYMENT_CANCEL_OR_REFUND")
        }

        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `requested refund only reconciles and does not load a refund or send email`() {
        val event = storedEvent(13, 26, "PAYMENT_REFUND_REQUESTED")

        handler.handle(13, "ORDER", 26, "PAYMENT_REFUND_REQUESTED")

        verify(paymentService).reconcileRequestedRefund(26, null)
        verifyNoInteractions(orderRepository, stripeService, orderMailService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `legacy inventory reviews park without spending automatic retries`() {
        val event = storedEvent(31, 19, "PAYMENT_INVENTORY_REVIEW")
        event.nextAttemptAt = clock.instant()

        repeat(2) { handler.handle(31, "ORDER", 19, "PAYMENT_INVENTORY_REVIEW") }

        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(PaymentInventoryReview.ERROR_CODE, event.lastErrorCode)
        assertEquals(0, event.attempts)
        assertNull(event.nextAttemptAt)
        assertNull(event.acknowledgedAt)
        verifyNoInteractions(paymentService, orderRepository, stripeService, orderMailService)
    }

    @Test
    fun `refund tasks pass the persisted attempt key through to the worker`() {
        val requested = storedEvent(19, 33, "PAYMENT_REFUND_REQUESTED", payload = """{"orderId":33,"refundAttemptKey":"old-request"}""")
        val conflict = storedEvent(20, 34, "PAYMENT_CONFLICT_REFUND", payload = """{"orderId":34,"refundAttemptKey":"old-conflict"}""")

        handler.handle(19, "ORDER", 99, "PAYMENT_CONFLICT_REFUND")
        handler.handle(20, "ORDER", 99, "PAYMENT_REFUND_REQUESTED")

        verify(paymentService).reconcileRequestedRefund(33, "old-request")
        verify(paymentService).reconcileConflictRefund(34, "old-conflict")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, requested.status)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, conflict.status)
    }

    @Test
    fun `refund request notice retries its stored snapshot after email failure`() {
        val notice = refundNotice(28, PaymentRefundStatus.PENDING)
        val event = storedEvent(15, 28, "REFUND_REQUESTED_NOTICE", payload = PaymentRefundNoticeCodec.encode(notice))
        doThrow(IllegalStateException("SMTP unavailable"))
            .doNothing()
            .`when`(orderMailService).sendRefundRequested(notice)

        assertFailsWith<IllegalStateException> {
            handler.handle(15, "ORDER", 28, "REFUND_REQUESTED_NOTICE")
        }
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
        assertFalse(handler.recordFailure(15, "IllegalStateException"))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals("IllegalStateException", event.lastErrorCode)
        assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)

        handler.handle(15, "ORDER", 28, "REFUND_REQUESTED_NOTICE")

        verify(orderMailService, times(2)).sendRefundRequested(notice)
        verifyNoInteractions(paymentService, orderRepository, stripeService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(null, event.lastErrorCode)
        assertEquals(null, event.nextAttemptAt)
    }

    @Test
    fun `refund confirmation email failure leaves confirmation outbox retryable`() {
        val notice = refundNotice(27, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))
        doThrow(IllegalStateException("SMTP unavailable"))
            .`when`(orderMailService).sendRefundConfirmation(notice)

        assertFailsWith<IllegalStateException> {
            handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED")
        }
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
        verifyNoInteractions(stripeService, orderRepository, paymentService)
    }

    @Test
    fun `refund notice dispatch uses the database route and original snapshot`() {
        val notice = refundNotice(27, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        handler.handle(14, "SHIPMENT", 999, "SHIPMENT_LABEL_REQUESTED")

        verify(orderMailService).sendRefundConfirmation(notice)
        verifyNoInteractions(shipmentOutboxProcessor, orderRepository, stripeService, paymentService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `refund notice with another order id is rejected before sending`() {
        val notice = refundNotice(999, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        assertFailsWith<IllegalArgumentException> { handler.handle(14, "ORDER", 999, "REFUND_CONFIRMED") }

        verifyNoInteractions(orderMailService, orderRepository, stripeService)
        assertEquals(OutboxEvent.Status.SENT, event.status)
    }

    @Test
    fun `legacy order id only confirmation fails safely and eventually needs replay`() {
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = """{"orderId":27}""")

        repeat(2) { attempt ->
            assertFailsWith<IllegalArgumentException> { handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED") }
            assertEquals(attempt == 1, handler.recordFailure(14, "IllegalArgumentException"))
        }

        verifyNoInteractions(orderMailService, orderRepository, stripeService, paymentService)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals("IllegalArgumentException", event.lastErrorCode)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `pending refund cannot produce a confirmation notice`() {
        val notice = refundNotice(27, PaymentRefundStatus.PENDING)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        assertFailsWith<IllegalArgumentException> { handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED") }

        verifyNoInteractions(orderMailService)
        assertEquals(OutboxEvent.Status.SENT, event.status)
    }

    @Test
    fun `webhook consumption reads event id from database payload and ignores stream route`() {
        val event = storedEvent(16, 0, "STRIPE_WEBHOOK", "PAYMENT", """{"stripeEventId":"evt_stored"}""")

        handler.handle(16, "ORDER", 999, "PAYMENT_CANCEL_OR_REFUND")

        verify(paymentService).processWebhookEvent("evt_stored")
        verify(paymentService, never()).reconcileCancellation(999)
        verifyNoInteractions(orderMailService, stripeService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `webhook failure is retried before acknowledgement`() {
        val event = storedEvent(16, 0, "STRIPE_WEBHOOK", "PAYMENT", """{"stripeEventId":"evt_retry"}""")
        doThrow(IllegalStateException("provider unavailable"))
            .doNothing()
            .`when`(paymentService).processWebhookEvent("evt_retry")

        assertFailsWith<IllegalStateException> { handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK") }
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertFalse(handler.recordFailure(16, "IllegalStateException"))

        handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK")

        verify(paymentService, times(2)).processWebhookEvent("evt_retry")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(null, event.lastErrorCode)
    }

    @Test
    fun `malformed webhook payload is not acknowledged`() {
        val event = storedEvent(16, 0, "STRIPE_WEBHOOK", "PAYMENT", """{"stripeEventId":42}""")

        assertFailsWith<IllegalArgumentException> { handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK") }

        verifyNoInteractions(paymentService)
        assertEquals(OutboxEvent.Status.SENT, event.status)
    }

    @Test
    fun `payment reconciliation delegates the database order id`() {
        val event = storedEvent(17, 31, "PAYMENT_RECONCILE")

        handler.handle(17, "PAYMENT", 0, "STRIPE_WEBHOOK")

        verify(paymentService).reconcilePayment(31)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `shipment command is delegated before outbox acknowledgement`() {
        val token = "7-0"
        val event = storedShipmentEvent(7, 30, "SHIPMENT_LABEL_REQUESTED", token)
        `when`(repository.findById(7)).thenReturn(Optional.of(event))

        assertTrue(handler.handle(7, "SHIPMENT", 30, "SHIPMENT_LABEL_REQUESTED", token))

        verify(shipmentOutboxProcessor).handle(30, "SHIPMENT_LABEL_REQUESTED")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `shipment dispatch notification is acknowledged only after successful send`() {
        val token = "8-0"
        val event = storedShipmentEvent(8, 30, "SHIPMENT_DISPATCHED", token)

        handler.handle(8, "SHIPMENT", 30, "SHIPMENT_DISPATCHED", token)

        verify(shipmentDispatchNotification).send(30)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `shipment send failure carries its lease and remains retryable`() {
        val token = "9-0"
        val event = storedShipmentEvent(9, 31, "SHIPMENT_DISPATCHED", token)
        doThrow(IllegalStateException("SMTP unavailable"))
            .`when`(shipmentDispatchNotification).send(31)

        val failure = assertFailsWith<ShipmentDeliveryFailure> {
            handler.handle(9, "SHIPMENT", 31, "SHIPMENT_DISPATCHED", token)
        }

        assertEquals("IllegalStateException", failure.cause?.javaClass?.simpleName)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_LEASE:$token", event.lastErrorCode)
        assertFalse(handler.recordFailure(9, "IllegalStateException", failure.leaseMarker))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(1, event.attempts)
        assertEquals("OUTBOX_RETRY:$token:IllegalStateException", event.lastErrorCode)
        assertFalse(handler.recordFailure(9, "IllegalStateException", failure.leaseMarker))
        assertEquals(1, event.attempts)
        verify(repository, never()).findById(9)
    }

    @Test
    fun `early shipment stream entry remains pending until relay commit is visible`() {
        val event = storedShipmentEvent(21, 33, "SHIPMENT_LABEL_REQUESTED", token = "21-0")
        event.status = OutboxEvent.Status.PENDING
        event.lastErrorCode = null

        val acknowledge = handler.handle(21, "SHIPMENT", 33, "SHIPMENT_LABEL_REQUESTED", "21-0")

        assertFalse(acknowledge)
        verifyNoInteractions(shipmentOutboxProcessor, shipmentDispatchNotification)
        assertEquals(OutboxEvent.Status.PENDING, event.status)
    }

    @Test
    fun `stale shipment record cannot run or overwrite a newer relay token`() {
        val event = storedShipmentEvent(22, 34, "SHIPMENT_LABEL_REQUESTED", token = "22-1")

        val acknowledge = handler.handle(22, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "22-0")

        assertTrue(acknowledge)
        verifyNoInteractions(shipmentOutboxProcessor, shipmentDispatchNotification)
        assertEquals("OUTBOX_SENT:22-1", event.lastErrorCode)
        assertEquals(OutboxEvent.Status.SENT, event.status)
    }

    @Test
    fun `shipment record from a rolled back relay is kept pending against the earlier committed token`() {
        val event = storedShipmentEvent(26, 34, "SHIPMENT_LABEL_REQUESTED", "26-0")

        assertFalse(handler.handle(26, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "26-1"))

        verifyNoInteractions(shipmentOutboxProcessor, shipmentDispatchNotification)
        assertEquals("OUTBOX_SENT:26-0", event.lastErrorCode)
        assertNull(event.acknowledgedAt)
    }

    @Test
    fun `active shipment lease acknowledges only strictly older valid stream records`() {
        val event = storedShipmentEvent(29, 34, "SHIPMENT_LABEL_REQUESTED", "30-10").apply {
            lastErrorCode = "OUTBOX_LEASE:30-10"
        }

        assertTrue(handler.handle(29, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "30-9"))
        assertFalse(handler.handle(29, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "30-11"))
        assertFalse(handler.handle(29, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "29-malformed"))
        assertFalse(handler.handle(29, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "29"))

        verifyNoInteractions(shipmentOutboxProcessor, shipmentDispatchNotification)
        assertEquals("OUTBOX_LEASE:30-10", event.lastErrorCode)
        assertNull(event.acknowledgedAt)
    }

    @Test
    fun `malformed committed shipment marker cannot acknowledge a mismatched stream record`() {
        val event = storedShipmentEvent(30, 34, "SHIPMENT_LABEL_REQUESTED", "31-invalid")

        assertFalse(handler.handle(30, "SHIPMENT", 34, "SHIPMENT_LABEL_REQUESTED", "29-0"))

        verifyNoInteractions(shipmentOutboxProcessor, shipmentDispatchNotification)
        assertEquals("OUTBOX_SENT:31-invalid", event.lastErrorCode)
        assertNull(event.acknowledgedAt)
    }

    @Test
    fun `late shipment failure cannot increment the attempts of another lease`() {
        val event = storedShipmentEvent(27, 35, "SHIPMENT_CANCEL_REQUESTED", "27-1").apply {
            lastErrorCode = "OUTBOX_LEASE:27-1"
            nextAttemptAt = clock.instant().plusSeconds(300)
        }

        assertFalse(handler.recordFailure(27, "CarrierException", ShipmentOutboxLease("27-0")))

        assertEquals(0, event.attempts)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_LEASE:27-1", event.lastErrorCode)
        assertEquals(clock.instant().plusSeconds(300), event.nextAttemptAt)
    }

    @Test
    fun `new relay attempt retries the same dispatch after backoff without running old stream records`() {
        val event = storedShipmentEvent(28, 35, "SHIPMENT_DISPATCHED", "28-0")
        doThrow(IllegalStateException("SMTP unavailable")).doNothing()
            .`when`(shipmentDispatchNotification).send(35)
        val failure = assertFailsWith<ShipmentDeliveryFailure> {
            handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0")
        }
        assertFalse(handler.recordFailure(28, "IllegalStateException", failure.leaseMarker))
        assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0"))
        verify(shipmentDispatchNotification).send(35)

        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_SENT:28-1"
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0"))
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-1"))

        verify(shipmentDispatchNotification, times(2)).send(35)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(1, event.attempts)
        assertNull(event.lastErrorCode)
    }

    @Test
    fun `concurrent duplicate shipment delivery cannot claim an active lease`() {
        val token = "23-0"
        val event = storedShipmentEvent(23, 35, "SHIPMENT_LABEL_REQUESTED", token)
        doAnswer {
            assertFalse(handler.handle(23, "SHIPMENT", 35, "SHIPMENT_LABEL_REQUESTED", token))
            null
        }.`when`(shipmentOutboxProcessor).handle(35, "SHIPMENT_LABEL_REQUESTED")

        handler.handle(23, "SHIPMENT", 35, "SHIPMENT_LABEL_REQUESTED", token)

        verify(shipmentOutboxProcessor).handle(35, "SHIPMENT_LABEL_REQUESTED")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `late shipment success cannot acknowledge a newer relay attempt`() {
        val token = "24-0"
        val event = storedShipmentEvent(24, 36, "SHIPMENT_LABEL_REQUESTED", token)
        val newerAttemptAt = clock.instant().plusSeconds(1)
        doAnswer {
            event.status = OutboxEvent.Status.SENT
            event.lastErrorCode = "OUTBOX_SENT:24-1"
            event.nextAttemptAt = newerAttemptAt
            null
        }.`when`(shipmentOutboxProcessor).handle(36, "SHIPMENT_LABEL_REQUESTED")

        handler.handle(24, "SHIPMENT", 36, "SHIPMENT_LABEL_REQUESTED", token)

        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_SENT:24-1", event.lastErrorCode)
        assertEquals(newerAttemptAt, event.nextAttemptAt)
        assertNull(event.acknowledgedAt)
    }

    @Test
    fun `consumer failures retry before moving to replay state`() {
        val event = storedEvent(6, 20, "PAYMENT_CANCEL_OR_REFUND")
        `when`(repository.findById(6)).thenReturn(Optional.of(event))

        assertFalse(handler.recordFailure(6))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(1, event.attempts)

        assertTrue(handler.recordFailure(6))
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(2, event.attempts)
    }

    @Test
    fun `already acknowledged event is not executed again or regressed by a late failure`() {
        val event = storedEvent(18, 31, "PAYMENT_RECONCILE")
        val acknowledgedAt = clock.instant().minusSeconds(30)
        event.status = OutboxEvent.Status.ACKNOWLEDGED
        event.acknowledgedAt = acknowledgedAt
        event.attempts = 1

        handler.handle(18, "ORDER", 31, "PAYMENT_RECONCILE")
        assertFalse(handler.recordFailure(18, "IllegalStateException"))

        verifyNoInteractions(paymentService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(acknowledgedAt, event.acknowledgedAt)
        assertEquals(1, event.attempts)
        assertEquals(null, event.lastErrorCode)
        assertEquals(null, event.nextAttemptAt)
        verify(repository, times(2)).lockById(18)
    }

    @Test
    fun `late successful worker keeps another workers acknowledgement timestamp`() {
        val event = storedEvent(19, 31, "PAYMENT_RECONCILE")
        val acknowledgedAt = clock.instant().minusSeconds(10)
        doAnswer {
            event.status = OutboxEvent.Status.ACKNOWLEDGED
            event.acknowledgedAt = acknowledgedAt
            null
        }.`when`(paymentService).reconcilePayment(31)

        handler.handle(19, "ORDER", 31, "PAYMENT_RECONCILE")

        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(acknowledgedAt, event.acknowledgedAt)
        verify(repository, times(2)).lockById(19)
    }

    private fun storedEvent(
        id: Long,
        aggregateId: Long,
        eventType: String,
        aggregateType: String = "ORDER",
        payload: String = """{"orderId":$aggregateId}""",
    ): OutboxEvent = OutboxEvent(
        id = id,
        aggregateType = aggregateType,
        aggregateId = aggregateId,
        eventType = eventType,
        payload = payload,
        status = OutboxEvent.Status.SENT,
    ).also {
        `when`(repository.findById(id)).thenReturn(Optional.of(it))
        `when`(repository.lockById(id)).thenReturn(it)
    }

    private fun storedShipmentEvent(
        id: Long,
        shipmentId: Long,
        eventType: String,
        token: String,
    ): OutboxEvent = storedEvent(id, shipmentId, eventType, "SHIPMENT").also {
        it.lastErrorCode = "OUTBOX_SENT:$token"
    }

    private fun refundNotice(orderId: Long, status: PaymentRefundStatus): PaymentRefundNotice = PaymentRefundNotice(
        orderId = orderId,
        refundAttemptKey = "attempt_original",
        refund = PaymentRefund(
            providerRefundId = "re_original",
            providerPaymentId = "pi_order_$orderId",
            amount = PaymentAmount(java.math.BigDecimal("25.00"), "USD"),
            status = status,
        ),
        requestedAt = LocalDateTime.parse("2026-07-25T09:10:11"),
        confirmedAt = if (status == PaymentRefundStatus.SUCCEEDED) LocalDateTime.parse("2026-07-25T09:12:11") else null,
        reason = "Original reason",
        reasonDetail = "Original details",
    )
}
