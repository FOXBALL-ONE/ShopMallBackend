package top.foxball.shopmall.service.payment

import com.stripe.StripeClient
import com.stripe.model.PaymentIntent
import com.stripe.model.Refund
import com.stripe.model.checkout.Session
import com.stripe.net.RequestOptions
import com.stripe.param.RefundCreateParams
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import top.foxball.shopmall.shared.PaymentOperationBusyException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaymentIntentCoordinatorTest {
    @Test
    fun `refund attempt key is sent as both metadata and idempotency key`() {
        val stripeClient = mock(StripeClient::class.java, RETURNS_DEEP_STUBS)
        val redis = unlockedRedis()
        val refunds = stripeClient.v1().refunds()
        `when`(refunds.create(any(RefundCreateParams::class.java), any(RequestOptions::class.java)))
            .thenReturn(Refund().apply { id = "re_new" })

        PaymentIntentCoordinator(stripeClient, redis).refund("pi_order", "attempt-new")

        val params = ArgumentCaptor.forClass(RefundCreateParams::class.java)
        val options = ArgumentCaptor.forClass(RequestOptions::class.java)
        verify(refunds).create(params.capture(), options.capture())
        assertEquals(mapOf("refundAttemptKey" to "attempt-new"), params.value.metadata)
        assertEquals("attempt-new", options.value.idempotencyKey)
        assertEquals("pi_order", params.value.paymentIntent)
    }

    @Test
    fun `processing Checkout cannot be acknowledged as cancelled`() {
        val stripeClient = mock(StripeClient::class.java, RETURNS_DEEP_STUBS)
        `when`(stripeClient.v1().checkout().sessions().retrieve("cs_processing"))
            .thenReturn(Session().apply {
                id = "cs_processing"
                status = "complete"
                paymentIntent = "pi_processing"
            })
        `when`(stripeClient.v1().paymentIntents().retrieve("pi_processing"))
            .thenReturn(PaymentIntent().apply { id = "pi_processing"; status = "processing" })

        assertFailsWith<PaymentOperationBusyException> {
            PaymentIntentCoordinator(stripeClient, unlockedRedis())
                .cancelOrRefund("cs_processing", "pi_processing", "attempt-cancel")
        }
        verify(stripeClient.v1().checkout().sessions(), never()).expire("cs_processing")
        verify(stripeClient.v1().refunds(), never())
            .create(any(RefundCreateParams::class.java), any(RequestOptions::class.java))
    }

    @Test
    fun `expired unpaid Checkout settles cancellation even if its intent remains incomplete`() {
        val stripeClient = mock(StripeClient::class.java, RETURNS_DEEP_STUBS)
        `when`(stripeClient.v1().checkout().sessions().retrieve("cs_expired"))
            .thenReturn(Session().apply {
                id = "cs_expired"
                status = "expired"
                paymentIntent = "pi_incomplete"
            })
        `when`(stripeClient.v1().paymentIntents().retrieve("pi_incomplete"))
            .thenReturn(PaymentIntent().apply { id = "pi_incomplete"; status = "requires_payment_method" })

        assertNull(PaymentIntentCoordinator(stripeClient, unlockedRedis())
            .cancelOrRefund("cs_expired", "pi_incomplete", "attempt-cancel"))
        verify(stripeClient.v1().checkout().sessions(), never()).expire("cs_expired")
        verify(stripeClient.v1().refunds(), never())
            .create(any(RefundCreateParams::class.java), any(RequestOptions::class.java))
    }

    @Test
    fun `occupied Redis lock fails payment compensation for retry`() {
        val stripeClient = mock(StripeClient::class.java)
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.setIfAbsent(anyString(), anyString(), any(Duration::class.java))).thenReturn(false)
        val coordinator = PaymentIntentCoordinator(stripeClient, redis)

        assertFailsWith<PaymentOperationBusyException> {
            coordinator.refund("pi_locked", "ORD-LOCKED:cancelled-order-refund")
        }

        verifyNoInteractions(stripeClient)
    }

    private fun unlockedRedis(): StringRedisTemplate {
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.setIfAbsent(anyString(), anyString(), any(Duration::class.java))).thenReturn(true)
        return redis
    }
}
