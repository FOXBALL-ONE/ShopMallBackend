package top.foxball.shopmall.service.payment

import org.mockito.Mockito.mock
import org.mockito.Mockito.any
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import top.foxball.shopmall.service.impl.OrderCheckoutServiceImpl
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentClientAction
import top.foxball.shopmall.service.payMent.PaymentCreateRequest
import top.foxball.shopmall.service.payMent.PaymentProviderError
import top.foxball.shopmall.service.payMent.PaymentProviderException
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentTransaction
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeProperties
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.math.BigDecimal
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
class OrderCheckoutServiceImplTest {
    private val repository = mock(OrderRepository::class.java)
    private val outboxRepository = mock(OutboxEventRepository::class.java)
    private val stripeService = mock(StripeService::class.java)
    private val clock = MutableClock(Instant.parse("2026-07-28T08:00:00Z"))
    private val properties = StripeProperties(
        secretKey = "sk_test_valid",
        webhookSecret = "whsec_test_valid",
        webhook = StripeProperties.WebhookProperties(URI("http://localhost:8080/webhook")),
        checkout = StripeProperties.CheckoutProperties(URI("http://localhost:3000")),
    )
    private val service = OrderCheckoutServiceImpl(
        repository,
        stripeService,
        properties,
        clock,
        transactionManager(),
        outboxRepository,
    )

    init {
        var plan: OutboxEvent? = null
        `when`(outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc("ORDER", 10, "STRIPE_CHECKOUT_CREATION"))
            .thenAnswer { plan }
        `when`(outboxRepository.save(any(OutboxEvent::class.java))).thenAnswer {
            it.getArgument<OutboxEvent>(0).also { saved -> plan = saved }
        }
    }

    @Test
    fun `cancellation waits for Stripe to confirm the Checkout session is closed`() {
        val payments = mock(OrderPaymentService::class.java)
        val guard = CheckoutCancellationGuard(stripeService, payments)
        val open = StripeCheckoutSession("cs_timeout", null, null, "open", null, "unpaid")
        val closed = StripeCheckoutSession("cs_timeout", null, null, "expired", null, "unpaid")
        `when`(stripeService.retrieveCheckoutSession("cs_timeout")).thenReturn(open, closed)
        `when`(stripeService.expireCheckoutSession("cs_timeout")).thenReturn(closed)

        assertTrue(guard.canRelease(10, "cs_timeout", null))
        val calls = org.mockito.Mockito.inOrder(stripeService)
        calls.verify(stripeService).retrieveCheckoutSession("cs_timeout")
        calls.verify(stripeService).expireCheckoutSession("cs_timeout")
        calls.verify(stripeService).retrieveCheckoutSession("cs_timeout")
        verifyNoInteractions(payments)
    }

    @Test
    fun `collection winning the Checkout expiry race reconciles instead of releasing stock`() {
        val payments = mock(OrderPaymentService::class.java)
        val guard = CheckoutCancellationGuard(stripeService, payments)
        val open = StripeCheckoutSession("cs_race", null, null, "open", null, "unpaid")
        val paid = StripeCheckoutSession("cs_race", "pi_race", null, "complete", null, "paid")
        val amount = PaymentAmount(BigDecimal("29.99"), "USD")
        `when`(stripeService.retrieveCheckoutSession("cs_race")).thenReturn(open, paid)
        `when`(stripeService.expireCheckoutSession("cs_race")).thenThrow(
            PaymentProviderException(PaymentProviderId("stripe"), PaymentProviderError.UNKNOWN, false, "Session already completed"),
        )
        `when`(stripeService.queryPayment(top.foxball.shopmall.service.payMent.PaymentQueryRequest("pi_race")))
            .thenReturn(PaymentTransaction("pi_race", amount, PaymentStatus.SUCCEEDED, amountReceived = amount))

        assertFalse(guard.canRelease(10, "cs_race", null))
        verify(payments).reconcilePayment(10)
    }

    @Test
    fun `processing payment cannot open another Checkout even before expiry`() {
        val order = pendingOrder(expiresAt = clock.instant().plusSeconds(600)).apply {
            paymentStatus = OrderPaymentStatus.PROCESSING
            stripeCheckoutSessionId = "cs_processing"
        }
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)

        assertFailsWith<OrderStatusException> { service.openCheckout(order.customerId, order.orderNo) }
        verifyNoInteractions(stripeService)
    }

    @Test
    fun `cancelled binding winner cannot return a payable checkout URL`() {
        val order = pendingOrder(expiresAt = clock.instant().plusSeconds(600))
        val cancelled = pendingOrder(expiresAt = order.expiresAt!!).apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.CANCELLED
            stripeCheckoutSessionId = "cs_cancelled"
        }
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(stripeService.createPayment(paymentCreateRequest(order))).thenReturn(
            checkoutTransaction("cs_cancelled", "pi_cancelled", "https://checkout.stripe.com/c/pay/cs_cancelled"),
        )
        `when`(repository.lockById(10)).thenReturn(order, cancelled)

        assertFailsWith<OrderStatusException> { service.openCheckout(order.customerId, order.orderNo) }
        verify(stripeService, never()).expireCheckoutSession("cs_cancelled")
    }

    @Test
    fun `retry after Stripe response timeout uses identical create request`() {
        val order = pendingOrder(expiresAt = Instant.parse("2026-07-28T08:25:00Z"))
        val expectedRequest = paymentCreateRequest(order)
        `when`(repository.lockById(10)).thenReturn(order)
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(repository.attachStripeCheckoutSession(10, "cs_recovered", "pi_recovered")).thenAnswer {
            order.stripeCheckoutSessionId = "cs_recovered"
            1
        }
        `when`(stripeService.retrieveCheckoutSession("cs_recovered")).thenReturn(
            StripeCheckoutSession("cs_recovered", "pi_recovered", "https://checkout.stripe.com/c/pay/cs_recovered",
                "open", expectedRequest.expiresAt, "unpaid"),
        )
        `when`(stripeService.createPayment(expectedRequest))
            .thenThrow(
                PaymentProviderException(
                    PaymentProviderId("stripe"),
                    PaymentProviderError.TEMPORARILY_UNAVAILABLE,
                    true,
                    "response timed out",
                ),
            )
            .thenReturn(
                checkoutTransaction(
                    "cs_recovered",
                    "pi_recovered",
                    "https://checkout.stripe.com/c/pay/cs_recovered",
                ),
            )

        assertFailsWith<PaymentProviderException> {
            service.openCheckout(order.customerId, order.orderNo)
        }
        clock.current = Instant.parse("2026-07-28T08:10:00Z")
        val result = service.openCheckout(order.customerId, order.orderNo)

        assertEquals(Instant.parse("2026-07-28T08:30:30Z"), expectedRequest.expiresAt)
        assertEquals("https://checkout.stripe.com/c/pay/cs_recovered", result.checkoutUrl)
        verify(stripeService, times(2)).createPayment(expectedRequest)
        verify(repository).attachStripeCheckoutSession(10, "cs_recovered", "pi_recovered")
        verify(outboxRepository).save(any(OutboxEvent::class.java))
    }

    @Test
    fun `a first request near the end of a 24 hour order still gets the Stripe minimum`() {
        val order = pendingOrder(expiresAt = clock.instant().plusSeconds(24 * 60 * 60L))
        order.createdAt = clock.instant()
        clock.current = requireNotNull(order.expiresAt).minusSeconds(10)
        val request = paymentCreateRequest(order)
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(repository.lockById(10)).thenReturn(order)
        `when`(stripeService.createPayment(request)).thenThrow(
            PaymentProviderException(PaymentProviderId("stripe"), PaymentProviderError.TEMPORARILY_UNAVAILABLE, true, "timeout"),
        )

        assertFailsWith<PaymentProviderException> { service.openCheckout(order.customerId, order.orderNo) }
        assertEquals(clock.instant().plusSeconds(1830), request.expiresAt)
        verify(stripeService).createPayment(request)
    }

    @Test
    fun `a first request at the beginning of a 24 hour order stays below the Stripe maximum`() {
        val order = pendingOrder(expiresAt = clock.instant().plusSeconds(24 * 60 * 60L))
        val request = paymentCreateRequest(order)
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(repository.lockById(10)).thenReturn(order)
        `when`(stripeService.createPayment(request)).thenThrow(
            PaymentProviderException(PaymentProviderId("stripe"), PaymentProviderError.TEMPORARILY_UNAVAILABLE, true, "timeout"),
        )

        assertFailsWith<PaymentProviderException> { service.openCheckout(order.customerId, order.orderNo) }
        assertEquals(requireNotNull(order.expiresAt).minusSeconds(30), request.expiresAt)
        verify(stripeService).createPayment(request)
    }

    @Test
    fun `conditional binding loser returns the winning checkout Session`() {
        val order = pendingOrder(expiresAt = Instant.parse("2026-07-28T09:00:00Z"))
        val winner = pendingOrder(expiresAt = order.expiresAt!!).apply {
            stripeCheckoutSessionId = "cs_winner"
            paymentIntentId = "pi_winner"
        }
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(stripeService.createPayment(paymentCreateRequest(order))).thenReturn(
            checkoutTransaction("cs_loser", "pi_loser", "https://checkout.stripe.com/c/pay/cs_loser"),
        )
        `when`(repository.attachStripeCheckoutSession(10, "cs_loser", "pi_loser")).thenReturn(0)
        `when`(repository.lockById(10)).thenReturn(order, winner, winner)
        `when`(stripeService.expireCheckoutSession("cs_loser")).thenReturn(
            StripeCheckoutSession("cs_loser", "pi_loser", null, "expired", null),
        )
        `when`(stripeService.retrieveCheckoutSession("cs_loser")).thenReturn(
            StripeCheckoutSession("cs_loser", "pi_loser", null, "expired", null),
        )
        `when`(stripeService.retrieveCheckoutSession("cs_winner")).thenReturn(
            StripeCheckoutSession(
                "cs_winner",
                "pi_winner",
                "https://checkout.stripe.com/c/pay/cs_winner",
                "open",
                null,
            ),
        )

        val result = service.openCheckout(order.customerId, order.orderNo)

        assertEquals("https://checkout.stripe.com/c/pay/cs_winner", result.checkoutUrl)
        verify(stripeService).expireCheckoutSession("cs_loser")
        verify(stripeService).retrieveCheckoutSession("cs_winner")
    }

    @Test
    fun `checkout rejects an order that is no longer pending payment`() {
        val order = pendingOrder(expiresAt = Instant.parse("2026-07-28T08:25:00Z")).apply {
            status = OrderStatus.PAID
        }
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)

        assertFailsWith<OrderStatusException> {
            service.openCheckout(order.customerId, order.orderNo)
        }
    }

    @Test
    fun `checkout rejects an expired pending order`() {
        val order = pendingOrder(expiresAt = Instant.parse("2026-07-28T08:00:00Z"))
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)

        assertFailsWith<OrderStatusException> {
            service.openCheckout(order.customerId, order.orderNo)
        }
    }

    @Test
    fun `checkout does not return a URL when the session expires before the order lock is acquired`() {
        val sessionExpiry = clock.instant().plusSeconds(30)
        val order = pendingOrder(expiresAt = sessionExpiry.plusSeconds(600)).apply {
            stripeCheckoutSessionId = "cs_expiring"
        }
        `when`(repository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
        `when`(stripeService.retrieveCheckoutSession("cs_expiring")).thenReturn(
            StripeCheckoutSession(
                "cs_expiring", "pi_expiring", "https://checkout.stripe.com/c/pay/cs_expiring",
                "open", sessionExpiry, "unpaid",
            ),
        )
        `when`(repository.lockById(10)).thenAnswer {
            clock.current = sessionExpiry
            order
        }

        assertFailsWith<OrderStatusException> { service.openCheckout(order.customerId, order.orderNo) }
        verify(repository, never()).attachPaymentIntentToStripeCheckoutSession("cs_expiring", "pi_expiring")
    }

    @Test
    fun `checkout rejects another customers order`() {
        val foreignOrder = pendingOrder(expiresAt = Instant.parse("2026-07-28T08:25:00Z")).apply {
            customerId = 8
        }
        `when`(repository.findByOrderNoAndCustomerId(foreignOrder.orderNo, 7)).thenReturn(null)
        `when`(repository.findByOrderNo(foreignOrder.orderNo)).thenReturn(foreignOrder)

        assertFailsWith<ForbiddenException> {
            service.openCheckout(7, foreignOrder.orderNo)
        }
    }

    private fun pendingOrder(expiresAt: Instant) = OrderEntity(
        id = 10,
        orderNo = "ORD-CHECKOUT-1",
        customerId = 7,
        status = OrderStatus.PENDING_PAYMENT,
        itemsSubtotal = BigDecimal("29.99"),
        totalAmount = BigDecimal("29.99"),
        currency = "USD",
        expiresAt = expiresAt,
    )

    private fun checkoutTransaction(sessionId: String, paymentIntentId: String, url: String) = PaymentTransaction(
        providerPaymentId = paymentIntentId,
        amount = PaymentAmount(BigDecimal("29.99"), "USD"),
        status = PaymentStatus.PENDING,
        clientAction = PaymentClientAction.Redirect(URI(url)),
        checkoutReference = sessionId,
        rawStatus = "open",
    )

    private fun paymentCreateRequest(order: OrderEntity) = PaymentCreateRequest(
        merchantPaymentId = order.orderNo,
        amount = PaymentAmount(order.totalAmount, order.currency),
        idempotencyKey = "${order.orderNo}:checkout-session",
        description = "Order ${order.orderNo}",
        returnUrl = URI(
            "http://localhost:3000/orders/${order.orderNo}/payment/result" +
                "?session_id=%7BCHECKOUT_SESSION_ID%7D",
        ),
        cancelUrl = URI("http://localhost:3000/orders/${order.orderNo}/payment/cancelled"),
        expiresAt = requireNotNull(order.expiresAt).coerceIn(
            clock.instant().plusSeconds(1830), clock.instant().plusSeconds(86370),
        ),
        metadata = mapOf("orderNo" to order.orderNo),
    )

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
    }

    private fun transactionManager() = object : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()
        override fun commit(status: TransactionStatus) = Unit
        override fun rollback(status: TransactionStatus) = Unit
    }
}
