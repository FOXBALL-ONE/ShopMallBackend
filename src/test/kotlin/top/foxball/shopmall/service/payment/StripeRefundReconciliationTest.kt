package top.foxball.shopmall.service.payment

import com.stripe.StripeClient
import com.stripe.model.Refund
import com.stripe.model.RefundCollection
import com.stripe.param.RefundListParams
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.stripe.StripeProperties
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.math.BigDecimal
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StripeRefundReconciliationTest {
    private val client = mock(StripeClient::class.java, RETURNS_DEEP_STUBS)
    private val service = StripeService(
        client,
        StripeProperties(
            secretKey = "sk_test_refunds",
            webhookSecret = "whsec_test_refunds",
            webhook = StripeProperties.WebhookProperties(URI("http://localhost:8080/webhook")),
            checkout = StripeProperties.CheckoutProperties(URI("http://localhost:3000")),
        ),
    )

    @Test
    fun `refund reconciliation includes all paged refunds and preserves attempt identities`() {
        val collection = mock(RefundCollection::class.java)
        val refunds = (1..101).map { index ->
            Refund().apply {
                id = "re_$index"
                paymentIntent = "pi_order"
                amount = 100L
                currency = "usd"
                status = if (index == 101) "failed" else "succeeded"
                metadata = if (index == 101) mapOf("refundAttemptKey" to "attempt-last") else emptyMap()
            }
        }
        `when`(collection.autoPagingIterable()).thenReturn(refunds)
        `when`(client.v1().refunds().list(any(RefundListParams::class.java))).thenReturn(collection)

        val result = service.listPaymentRefunds("pi_order")

        assertEquals(101, result.size)
        assertEquals(BigDecimal("1.00"), result.first().refund.amount.value)
        assertEquals("USD", result.first().refund.amount.currency)
        assertEquals(PaymentRefundStatus.FAILED, result.last().refund.status)
        assertEquals("attempt-last", result.last().attemptKey)
        val params = ArgumentCaptor.forClass(RefundListParams::class.java)
        verify(client.v1().refunds()).list(params.capture())
        assertEquals("pi_order", params.value.paymentIntent)
    }

    @Test
    fun `refund for another PaymentIntent is rejected`() {
        val collection = mock(RefundCollection::class.java)
        `when`(collection.autoPagingIterable()).thenReturn(listOf(
            Refund().apply { id = "re_foreign"; paymentIntent = "pi_foreign" },
        ))
        `when`(client.v1().refunds().list(any(RefundListParams::class.java))).thenReturn(collection)

        assertFailsWith<IllegalStateException> { service.listPaymentRefunds("pi_order") }
    }
}
