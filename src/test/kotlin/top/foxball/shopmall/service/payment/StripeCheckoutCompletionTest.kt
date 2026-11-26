package top.foxball.shopmall.service.payment

import com.stripe.StripeClient
import com.stripe.model.Event
import com.stripe.model.EventCollection
import com.stripe.model.StripeObject
import com.stripe.param.EventListParams
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeProperties
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.net.URI
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StripeCheckoutCompletionTest {
    private val client = mock(StripeClient::class.java, RETURNS_DEEP_STUBS)
    private val service = StripeService(
        client,
        StripeProperties(
            secretKey = "sk_test_completion_fixture",
            webhookSecret = "whsec_completion_fixture",
            webhook = StripeProperties.WebhookProperties(URI("http://localhost:8080/webhook")),
            checkout = StripeProperties.CheckoutProperties(URI("http://localhost:3000")),
        ),
    )
    private val completedAt = Instant.parse("2026-07-28T08:31:00Z")
    private val session = StripeCheckoutSession(
        id = "cs_order",
        paymentIntentId = "pi_order",
        url = null,
        status = "complete",
        expiresAt = null,
        createdAt = completedAt.minusSeconds(300),
    )

    @Test
    fun `retrieved completion event works with a historical Stripe API version`() {
        val event = completionEvent(session.id)
        assertTrue(event.dataObjectDeserializer.getObject().isEmpty)
        `when`(client.v1().events().retrieve(event.id)).thenReturn(event)

        assertEquals(completedAt, service.checkoutCompletedAt(session, event.id))
    }

    @Test
    fun `event list skips other sessions and non-complete snapshots`() {
        val events = mock(EventCollection::class.java)
        `when`(events.autoPagingIterable()).thenReturn(listOf(
            completionEvent("cs_unrelated"),
            completionEvent(session.id, status = "open"),
            completionEvent(session.id),
        ))
        `when`(client.v1().events().list(any(EventListParams::class.java))).thenReturn(events)

        assertEquals(completedAt, service.checkoutCompletedAt(session, null))
    }

    @Test
    fun `retrieved completion event cannot supply a timestamp for another session`() {
        val event = completionEvent("cs_unrelated")
        `when`(client.v1().events().retrieve(event.id)).thenReturn(event)

        assertFailsWith<IllegalStateException> { service.checkoutCompletedAt(session, event.id) }
    }

    private fun completionEvent(sessionId: String, status: String = "complete"): Event =
        StripeObject.deserializeStripeObject(
            """{
                "id": "evt_completion",
                "object": "event",
                "api_version": "2024-06-20",
                "created": ${completedAt.epochSecond},
                "type": "checkout.session.completed",
                "data": {"object": {"id": "$sessionId", "object": "checkout.session", "status": "$status"}}
            }""",
            Event::class.java,
            null,
        )
}
