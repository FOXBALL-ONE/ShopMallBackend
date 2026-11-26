package top.foxball.shopmall.service.payment

import com.stripe.StripeClient
import com.stripe.exception.IdempotencyException
import com.stripe.exception.InvalidRequestException
import com.stripe.model.StripeError
import com.stripe.model.checkout.Session
import com.stripe.net.RequestOptions
import com.stripe.param.checkout.SessionCreateParams
import com.stripe.service.CheckoutService
import com.stripe.service.V1Services
import com.stripe.service.checkout.SessionService
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentClientAction
import top.foxball.shopmall.service.payMent.PaymentCreateRequest
import top.foxball.shopmall.service.payMent.PaymentProviderException
import top.foxball.shopmall.service.payMent.stripe.StripeProperties
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.math.BigDecimal
import java.net.URI
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class StripeCheckoutCreationTest {
    private val stripeClient = mock(StripeClient::class.java)
    private val v1Services = mock(V1Services::class.java)
    private val checkout = mock(CheckoutService::class.java)
    private val sessions = mock(SessionService::class.java)
    private val service = StripeService(
        stripeClient,
        StripeProperties(
            secretKey = "sk_test_checkout",
            webhookSecret = "whsec_test_checkout",
            webhook = StripeProperties.WebhookProperties(URI("http://localhost:8080/webhook")),
            checkout = StripeProperties.CheckoutProperties(URI("http://localhost:3000")),
        ),
    )
    private val request = PaymentCreateRequest(
        merchantPaymentId = "ORDER-1",
        amount = PaymentAmount(BigDecimal("0.50"), "USD"),
        idempotencyKey = "ORDER-1:checkout-session",
        returnUrl = URI("http://localhost:3000/success"),
        cancelUrl = URI("http://localhost:3000/cancelled"),
        expiresAt = Instant.parse("2026-07-28T08:31:00Z"),
    )

    init {
        `when`(stripeClient.v1()).thenReturn(v1Services)
        `when`(v1Services.checkout()).thenReturn(checkout)
        `when`(checkout.sessions()).thenReturn(sessions)
    }

    @Test
    fun `legacy idempotency mismatch replays the original parameters with the same key`() {
        val mismatch = mock(IdempotencyException::class.java)
        `when`(mismatch.stripeError).thenReturn(StripeError().apply {
            message = "Keys for idempotent requests can only be used with the same parameters they were first used with."
        })
        val legacy = Session().apply { id = "cs_old"; status = "complete"; paymentStatus = "paid" }
        `when`(sessions.create(any(SessionCreateParams::class.java), any(RequestOptions::class.java)))
            .thenThrow(mismatch).thenReturn(legacy)

        val result = service.createPayment(request)

        val params = ArgumentCaptor.forClass(SessionCreateParams::class.java)
        val options = ArgumentCaptor.forClass(RequestOptions::class.java)
        verify(sessions, times(2)).create(params.capture(), options.capture())
        assertEquals(request.expiresAt?.epochSecond, params.allValues[0].expiresAt)
        assertNull(params.allValues[1].expiresAt)
        assertEquals(
            params.allValues[0].toMap().filterKeys { it != "expires_at" },
            params.allValues[1].toMap(),
        )
        assertEquals(listOf(request.idempotencyKey, request.idempotencyKey), options.allValues.map { it.idempotencyKey })
        assertEquals("cs_old", result.checkoutReference)
        assertEquals(PaymentClientAction.None, result.clientAction)
    }

    @Test
    fun `an in progress idempotency key does not trigger legacy replay`() {
        val busy = mock(IdempotencyException::class.java)
        `when`(busy.code).thenReturn("idempotency_key_in_use")
        `when`(sessions.create(any(SessionCreateParams::class.java), any(RequestOptions::class.java))).thenThrow(busy)

        assertFailsWith<PaymentProviderException> { service.createPayment(request) }

        verify(sessions).create(any(SessionCreateParams::class.java), any(RequestOptions::class.java))
    }

    @Test
    fun `rejected frozen expiry uses a separate stable key to recover without creating duplicates`() {
        val expired = InvalidRequestException("Checkout creation rejected", null, null, null, 400, null).apply {
            stripeError = StripeError().apply {
                message = "The `expires_at` timestamp must be at least 30 minutes from Checkout Session creation."
            }
        }
        val session = Session().apply { id = "cs_recovered"; status = "open"; paymentStatus = "unpaid" }
        `when`(sessions.create(any(SessionCreateParams::class.java), any(RequestOptions::class.java)))
            .thenThrow(expired).thenReturn(session).thenThrow(expired).thenReturn(session)

        assertEquals("cs_recovered", service.createPayment(request).checkoutReference)
        assertEquals("cs_recovered", service.createPayment(request).checkoutReference)

        val params = ArgumentCaptor.forClass(SessionCreateParams::class.java)
        val options = ArgumentCaptor.forClass(RequestOptions::class.java)
        verify(sessions, times(4)).create(params.capture(), options.capture())
        val keys = options.allValues.map { it.idempotencyKey }
        assertEquals(listOf(request.idempotencyKey, keys[1], request.idempotencyKey, keys[1]), keys)
        assertNotEquals(request.idempotencyKey, keys[1])
        assertEquals(listOf(request.expiresAt?.epochSecond, null, request.expiresAt?.epochSecond, null),
            params.allValues.map { it.expiresAt })
        assertEquals(params.allValues[0].toMap().filterKeys { it != "expires_at" }, params.allValues[1].toMap())
        assertEquals(params.allValues[1].toMap(), params.allValues[3].toMap())
    }

    @Test
    fun `unrelated invalid requests are not restarted with a new key`() {
        val invalid = InvalidRequestException("Invalid line items", null, null, null, 400, null)
        `when`(sessions.create(any(SessionCreateParams::class.java), any(RequestOptions::class.java))).thenThrow(invalid)

        assertFailsWith<PaymentProviderException> { service.createPayment(request) }

        verify(sessions).create(any(SessionCreateParams::class.java), any(RequestOptions::class.java))
    }

    @Test
    fun `USD below the checkout minimum is rejected before contacting Stripe`() {
        assertFailsWith<IllegalArgumentException> {
            service.createPayment(request.copy(amount = PaymentAmount(BigDecimal("0.49"), "USD")))
        }
        verifyNoInteractions(sessions)
    }
}
