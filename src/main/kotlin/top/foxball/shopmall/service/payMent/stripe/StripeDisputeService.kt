package top.foxball.shopmall.service.payMent.stripe

import com.stripe.StripeClient
import org.springframework.stereotype.Service
import top.foxball.shopmall.service.PaymentDisputeCase
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.util.Currency

internal const val STRIPE_CHARGEBACK_LOST = "STRIPE_CHARGEBACK_LOST"

@Service
class StripeDisputeService(private val client: StripeClient, private val clock: Clock) {
    fun retrieve(disputeId: String, paymentIntentId: String): PaymentDisputeCase {
        val dispute = client.v1().disputes().retrieve(disputeId)
        val associatedPayment = dispute.paymentIntent ?: dispute.charge?.let {
            client.v1().charges().retrieve(it).paymentIntent
        }
        check(dispute.id == disputeId && associatedPayment == paymentIntentId) {
            "Stripe dispute does not match the order payment"
        }
        val currency = requireNotNull(dispute.currency).uppercase()
        return PaymentDisputeCase(
            disputeId = disputeId,
            providerStatus = requireNotNull(dispute.status),
            amount = BigDecimal.valueOf(requireNotNull(dispute.amount), Currency.getInstance(currency).defaultFractionDigits),
            currency = currency,
            reason = dispute.reason,
            respondBy = dispute.evidenceDetails?.dueBy?.let { LocalDateTime.ofInstant(Instant.ofEpochSecond(it), clock.zone) },
        )
    }

    fun resolvePaymentIntent(chargeId: String): String? = client.v1().charges().retrieve(chargeId).paymentIntent
}
