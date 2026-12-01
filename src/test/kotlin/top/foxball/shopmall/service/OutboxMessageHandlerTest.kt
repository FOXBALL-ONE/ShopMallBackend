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
import org.springframework.mail.MailAuthenticationException
import org.springframework.mail.MailSendException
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
import top.foxball.shopmall.service.impl.OutboxDeliveryFailure
import top.foxball.shopmall.service.impl.ShipmentDispatchNotification
import top.foxball.shopmall.service.impl.OutboxDeliveryLease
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
import kotlin.test.assertIs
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

        `when`(orderMailService.preparePaymentConfirmation(19, "https://pay.stripe.com/receipts/payment-19", "4/4-0"))
            .thenReturn({})
        handler.handle(4, "ORDER", 19, "PAID", "4-0")

        verify(stripeService).retrievePaymentReceiptUrl("pi_order_19")
        verify(orderMailService).preparePaymentConfirmation(19, "https://pay.stripe.com/receipts/payment-19", "4/4-0")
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

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(9, "ORDER", 22, "PAID", "9-0")
        }

        assertIs<IllegalStateException>(failure.cause)
        verifyNoInteractions(orderMailService)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `payment worker superseded during receipt lookup does not send email`() {
        val event = storedEvent(9, 22, "PAID")
        `when`(orderRepository.findById(22)).thenReturn(Optional.of(OrderEntity(id = 22, paymentIntentId = "pi_order_22")))
        val receiptUrl = "https://pay.stripe.com/receipts/payment-22"
        `when`(stripeService.retrievePaymentReceiptUrl("pi_order_22")).thenAnswer {
            event.lastErrorCode = "OUTBOX_SENT:9-1"
            receiptUrl
        }.thenReturn(receiptUrl)

        val attempted = mutableListOf<String>()
        `when`(orderMailService.preparePaymentConfirmation(22, receiptUrl, "9/9-0"))
            .thenReturn({ attempted += "9-0" })
        `when`(orderMailService.preparePaymentConfirmation(22, receiptUrl, "9/9-1"))
            .thenReturn({ attempted += "9-1" })
        assertTrue(handler.handle(9, "ORDER", 22, "PAID", "9-0"))
        assertTrue(attempted.isEmpty())
        assertTrue(handler.handle(9, "ORDER", 22, "PAID", "9-1"))
        assertEquals(listOf("9-1"), attempted)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `paid order transport failure goes to manual review`() {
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
        `when`(orderMailService.preparePaymentConfirmation(24, receiptUrl, "11/11-0"))
            .thenReturn({ error("SMTP response lost") })

        assertTrue(handler.handle(11, "ORDER", 24, "PAID", "11-0"))
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals("OUTBOX_MAYBE:11-0", event.lastErrorCode)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `shipment authentication and connect failures remain retryable before mail is accepted`() {
        val connectCause = jakarta.mail.MessagingException("Synthetic failure connecting to mail server")
        val failures = listOf(
            MailAuthenticationException("Synthetic authentication failure"),
            MailSendException("Synthetic connection failure", connectCause, mapOf(Any() to connectCause)),
        )
        failures.forEachIndexed { index, transportFailure ->
            val id = 40L + index
            val token = "$id-0"
            val event = storedShipmentEvent(id, id, "SHIPMENT_DISPATCHED", token)
            `when`(shipmentDispatchNotification.prepare(id, "$id/$token")).thenReturn({ throw transportFailure })

            val failure = assertFailsWith<OutboxDeliveryFailure> {
                handler.handle(id, "SHIPMENT", id, "SHIPMENT_DISPATCHED", token)
            }
            assertEquals(transportFailure, failure.cause)
            assertFalse(handler.recordFailure(id, failure.cause?.javaClass?.simpleName, failure.lease))
            assertEquals(OutboxEvent.Status.PENDING, event.status)
            assertEquals("OUTBOX_RETRY:$token:MAIL_PRE", event.lastErrorCode)
        }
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

        `when`(orderMailService.preparePaymentConfirmation(23, null, "10/10-0")).thenReturn({})
        handler.handle(10, "ORDER", 23, "PAID", "10-0")

        verify(stripeService, never()).retrievePaymentReceiptUrl(org.mockito.ArgumentMatchers.anyString())
        verify(orderMailService).preparePaymentConfirmation(23, null, "10/10-0")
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

        `when`(orderMailService.preparePaymentConfirmation(25, receiptUrl, "12/12-0")).thenReturn({})
        handler.handle(12, "ORDER", 25, "PAID", "12-0")

        verify(orderRepository).attachPaymentIntentToStripeCheckoutSession("cs_order_25", "pi_order_25")
        verify(orderMailService).preparePaymentConfirmation(25, receiptUrl, "12/12-0")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(clock.instant(), event.acknowledgedAt)
    }

    @Test
    fun `payment compensation is acknowledged only after payment handler succeeds`() {
        val event = storedEvent(5, 20, "PAYMENT_CANCEL_OR_REFUND")
        `when`(repository.findById(5)).thenReturn(Optional.of(event))

        handler.handle(5, "ORDER", 20, "PAYMENT_CANCEL_OR_REFUND", "5-0")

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

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(8, "ORDER", 21, "PAYMENT_CANCEL_OR_REFUND", "8-0")
        }

        assertIs<PaymentOperationBusyException>(failure.cause)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `requested refund only reconciles and does not load a refund or send email`() {
        val event = storedEvent(13, 26, "PAYMENT_REFUND_REQUESTED")

        handler.handle(13, "ORDER", 26, "PAYMENT_REFUND_REQUESTED", "13-0")

        verify(paymentService).reconcileRequestedRefund(26, null)
        verifyNoInteractions(orderRepository, stripeService, orderMailService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `legacy inventory reviews park without spending automatic retries`() {
        val event = storedEvent(31, 19, "PAYMENT_INVENTORY_REVIEW")
        event.nextAttemptAt = clock.instant()

        repeat(2) { handler.handle(31, "ORDER", 19, "PAYMENT_INVENTORY_REVIEW", "31-0") }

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

        handler.handle(19, "ORDER", 99, "PAYMENT_CONFLICT_REFUND", "19-0")
        handler.handle(20, "ORDER", 99, "PAYMENT_REFUND_REQUESTED", "20-0")

        verify(paymentService).reconcileRequestedRefund(33, "old-request")
        verify(paymentService).reconcileConflictRefund(34, "old-conflict")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, requested.status)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, conflict.status)
    }

    @Test
    fun `refund request notice retries its stored snapshot after preparation failure`() {
        val notice = refundNotice(28, PaymentRefundStatus.PENDING)
        val event = storedEvent(15, 28, "REFUND_REQUESTED_NOTICE", payload = PaymentRefundNoticeCodec.encode(notice))
        `when`(orderMailService.prepareRefundRequested(notice, "15/15-0")).thenThrow(IllegalStateException("Template unavailable"))
        `when`(orderMailService.prepareRefundRequested(notice, "15/15-1")).thenReturn({})

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(15, "ORDER", 28, "REFUND_REQUESTED_NOTICE", "15-0")
        }
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(null, event.acknowledgedAt)
        assertFalse(handler.recordFailure(15, "IllegalStateException", failure.lease))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals("OUTBOX_RETRY:15-0:MAIL_PRE", event.lastErrorCode)
        assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)
        assertTrue(handler.handle(15, "ORDER", 28, "REFUND_REQUESTED_NOTICE", "15-0"))
        verify(orderMailService).prepareRefundRequested(notice, "15/15-0")
        assertEquals(OutboxEvent.Status.PENDING, event.status)

        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_SENT:15-1"
        handler.handle(15, "ORDER", 28, "REFUND_REQUESTED_NOTICE", "15-1")

        verify(orderMailService).prepareRefundRequested(notice, "15/15-1")
        verifyNoInteractions(paymentService, orderRepository, stripeService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(null, event.lastErrorCode)
        assertEquals(null, event.nextAttemptAt)
    }

    @Test
    fun `refund confirmation transport failure cannot trigger a blind retry`() {
        val notice = refundNotice(27, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))
        `when`(orderMailService.prepareRefundConfirmation(notice, "14/14-0"))
            .thenReturn({ error("SMTP response lost") })

        repeat(2) { assertTrue(handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED", "14-0")) }
        verify(orderMailService).prepareRefundConfirmation(notice, "14/14-0")
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals("OUTBOX_MAYBE:14-0", event.lastErrorCode)
        assertEquals(null, event.acknowledgedAt)
        verifyNoInteractions(stripeService, orderRepository, paymentService)
    }

    @Test
    fun `refund notice dispatch uses the database route and original snapshot`() {
        val notice = refundNotice(27, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        `when`(orderMailService.prepareRefundConfirmation(notice, "14/14-0")).thenReturn({})
        handler.handle(14, "SHIPMENT", 999, "SHIPMENT_LABEL_REQUESTED", "14-0")

        verify(orderMailService).prepareRefundConfirmation(notice, "14/14-0")
        verifyNoInteractions(shipmentOutboxProcessor, orderRepository, stripeService, paymentService)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `refund notice with another order id is rejected before sending`() {
        val notice = refundNotice(999, PaymentRefundStatus.SUCCEEDED)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        assertTrue(handler.handle(14, "ORDER", 999, "REFUND_CONFIRMED", "14-0"))

        verifyNoInteractions(orderMailService, orderRepository, stripeService)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(PaymentRefundNoticeCodec.UNRECOVERABLE_ERROR_CODE, event.lastErrorCode)
    }

    @Test
    fun `legacy order id only confirmation goes directly to manual review`() {
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = """{"orderId":27}""")

        assertTrue(handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED", "14-0"))
        assertTrue(handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED", "14-0"))

        verifyNoInteractions(orderMailService, orderRepository, stripeService, paymentService)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(PaymentRefundNoticeCodec.UNRECOVERABLE_ERROR_CODE, event.lastErrorCode)
        assertEquals(0, event.attempts)
        assertNull(event.nextAttemptAt)
        assertTrue(PaymentRefundNoticeCodec.replayBlockReason(event).orEmpty().contains("邮件投递记录"))
        assertEquals(null, event.acknowledgedAt)
    }

    @Test
    fun `pending refund cannot produce a confirmation notice`() {
        val notice = refundNotice(27, PaymentRefundStatus.PENDING)
        val event = storedEvent(14, 27, "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice))

        assertTrue(handler.handle(14, "ORDER", 27, "REFUND_CONFIRMED", "14-0"))

        verifyNoInteractions(orderMailService)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(PaymentRefundNoticeCodec.UNRECOVERABLE_ERROR_CODE, event.lastErrorCode)
    }

    @Test
    fun `webhook consumption reads event id from database payload and ignores stream route`() {
        val event = storedEvent(16, 0, "STRIPE_WEBHOOK", "PAYMENT", """{"stripeEventId":"evt_stored"}""")

        handler.handle(16, "ORDER", 999, "PAYMENT_CANCEL_OR_REFUND", "16-0")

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

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK", "16-0")
        }
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertFalse(handler.recordFailure(16, "IllegalStateException", failure.lease))
        assertTrue(handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK", "16-0"))

        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_SENT:16-1"
        handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK", "16-1")

        verify(paymentService, times(2)).processWebhookEvent("evt_retry")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(null, event.lastErrorCode)
    }

    @Test
    fun `malformed webhook payload is not acknowledged`() {
        val event = storedEvent(16, 0, "STRIPE_WEBHOOK", "PAYMENT", """{"stripeEventId":42}""")

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(16, "PAYMENT", 0, "STRIPE_WEBHOOK", "16-0")
        }
        assertIs<IllegalArgumentException>(failure.cause)

        verifyNoInteractions(paymentService)
        assertEquals(OutboxEvent.Status.SENT, event.status)
    }

    @Test
    fun `payment reconciliation delegates the database order id`() {
        val event = storedEvent(17, 31, "PAYMENT_RECONCILE")

        handler.handle(17, "PAYMENT", 0, "STRIPE_WEBHOOK", "17-0")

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

        var sent = false
        `when`(shipmentDispatchNotification.prepare(30, "8/$token")).thenReturn({
            assertEquals("OUTBOX_MAIL:$token", event.lastErrorCode)
            assertNull(event.acknowledgedAt)
            sent = true
        })
        handler.handle(8, "SHIPMENT", 30, "SHIPMENT_DISPATCHED", token)

        assertTrue(sent)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
    }

    @Test
    fun `shipment preparation failure carries its lease and remains retryable`() {
        val token = "9-0"
        val event = storedShipmentEvent(9, 31, "SHIPMENT_DISPATCHED", token)
        `when`(shipmentDispatchNotification.prepare(31, "9/$token"))
            .thenThrow(IllegalStateException("Shipment lookup failed"))

        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(9, "SHIPMENT", 31, "SHIPMENT_DISPATCHED", token)
        }

        assertEquals("IllegalStateException", failure.cause?.javaClass?.simpleName)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_MPRE:$token", event.lastErrorCode)
        assertFalse(handler.recordFailure(9, "IllegalStateException", failure.lease))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(1, event.attempts)
        assertEquals("OUTBOX_RETRY:$token:MAIL_PRE", event.lastErrorCode)
        assertFalse(handler.recordFailure(9, "IllegalStateException", failure.lease))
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

        assertFalse(handler.recordFailure(27, "CarrierException", OutboxDeliveryLease("27-0")))

        assertEquals(0, event.attempts)
        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_LEASE:27-1", event.lastErrorCode)
        assertEquals(clock.instant().plusSeconds(300), event.nextAttemptAt)
    }

    @Test
    fun `new relay attempt retries the same dispatch after backoff without running old stream records`() {
        val event = storedShipmentEvent(28, 35, "SHIPMENT_DISPATCHED", "28-0")
        `when`(shipmentDispatchNotification.prepare(35, "28/28-0")).thenThrow(IllegalStateException("Carrier link unavailable"))
        `when`(shipmentDispatchNotification.prepare(35, "28/28-1")).thenReturn({})
        val failure = assertFailsWith<OutboxDeliveryFailure> {
            handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0")
        }
        assertFalse(handler.recordFailure(28, "IllegalStateException", failure.lease))
        assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0"))
        verify(shipmentDispatchNotification).prepare(35, "28/28-0")

        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_SENT:28-1"
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-0"))
        assertTrue(handler.handle(28, "SHIPMENT", 35, "SHIPMENT_DISPATCHED", "28-1"))

        verify(shipmentDispatchNotification).prepare(35, "28/28-1")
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
        val firstLease = OutboxDeliveryLease("6-0")
        event.lastErrorCode = firstLease.value

        assertFalse(handler.recordFailure(6, "ProviderUnavailable", firstLease))
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(1, event.attempts)

        val nextLease = OutboxDeliveryLease("6-1")
        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = nextLease.value
        assertFalse(handler.recordFailure(6, "ProviderUnavailable", firstLease))
        assertEquals(1, event.attempts)
        assertTrue(handler.recordFailure(6, "ProviderUnavailable", nextLease))
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(2, event.attempts)
    }

    @Test
    fun `payment mail only runs for the current delivery after an operator replay`() {
        val event = storedEvent(32, 51, "PAID").apply {
            status = OutboxEvent.Status.NEEDS_REPLAY
            attempts = 2
            lastErrorCode = "MailUnavailable"
        }
        val old = OutboxDeliveryLease("32-0")
        assertTrue(handler.handle(32, "ORDER", 51, "PAID", old.recordId))
        assertFalse(handler.recordFailure(32, "MailUnavailable", old))
        assertEquals(2, event.attempts)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)

        event.status = OutboxEvent.Status.PENDING
        event.attempts = 0
        event.lastErrorCode = null
        event.nextAttemptAt = clock.instant()
        handler.handle(32, "ORDER", 51, "PAID", old.recordId)
        verifyNoInteractions(orderRepository, orderMailService)
        assertEquals(OutboxEvent.Status.PENDING, event.status)

        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_SENT:32-1"
        `when`(orderRepository.findById(51)).thenReturn(Optional.of(OrderEntity(id = 51)))
        `when`(orderMailService.preparePaymentConfirmation(51, null, "32/32-1")).thenReturn({
            assertFalse(handler.handle(32, "ORDER", 51, "PAID", "32-1"))
            assertFalse(handler.recordFailure(32, "MailUnavailable", old))
        })
        assertTrue(handler.handle(32, "ORDER", 51, "PAID", old.recordId))
        assertTrue(handler.handle(32, "ORDER", 51, "PAID", "32-1"))

        verify(orderMailService).preparePaymentConfirmation(51, null, "32/32-1")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, event.status)
        assertEquals(0, event.attempts)
    }

    @Test
    fun `already acknowledged event is not executed again or regressed by a late failure`() {
        val event = storedEvent(18, 31, "PAYMENT_RECONCILE")
        val acknowledgedAt = clock.instant().minusSeconds(30)
        event.status = OutboxEvent.Status.ACKNOWLEDGED
        event.acknowledgedAt = acknowledgedAt
        event.attempts = 1
        event.lastErrorCode = null

        handler.handle(18, "ORDER", 31, "PAYMENT_RECONCILE", "18-0")
        assertFalse(handler.recordFailure(18, "IllegalStateException", OutboxDeliveryLease("18-0")))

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

        handler.handle(19, "ORDER", 31, "PAYMENT_RECONCILE", "19-0")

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
        lastErrorCode = "OUTBOX_SENT:$id-0",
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
