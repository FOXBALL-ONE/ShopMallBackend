package top.foxball.shopmall.service

import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDateTime

data class PaymentDisputeCase(
    val disputeId: String,
    val providerStatus: String,
    val amount: BigDecimal,
    val currency: String,
    val reason: String?,
    val respondBy: LocalDateTime?,
) {
    fun encode(): String = mapper.writeValueAsString(
        mapOf(
            "disputeId" to disputeId,
            "providerStatus" to providerStatus,
            "amount" to amount,
            "currency" to currency,
            "reason" to reason,
            "respondBy" to respondBy?.toString(),
        ),
    )

    companion object {
        const val EVENT_TYPE = "PAYMENT_DISPUTE"
        val webhookEventTypes = setOf("charge.dispute.created", "charge.dispute.updated", "charge.dispute.closed")
        private val mapper = JsonMapper()

        fun decodeOrNull(payload: String): PaymentDisputeCase? = runCatching {
            val value = mapper.readTree(payload)
            PaymentDisputeCase(
                value.required("disputeId").asString(),
                value.required("providerStatus").asString(),
                value.required("amount").decimalValue(),
                value.required("currency").asString(),
                value.get("reason")?.takeUnless { it.isNull }?.asString(),
                value.get("respondBy")?.takeUnless { it.isNull }?.asString()?.let(LocalDateTime::parse),
            )
        }.getOrNull()
    }
}
