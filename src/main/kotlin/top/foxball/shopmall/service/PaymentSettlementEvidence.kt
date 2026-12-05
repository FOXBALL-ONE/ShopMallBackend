package top.foxball.shopmall.service

import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.payMent.PaymentAmount
import java.time.Instant

internal object PaymentSettlementEvidence {
    const val RECEIPT = "PAYMENT_SETTLEMENT_RECEIPT"
    const val UNDATED_RECEIPT = "PAYMENT_RECEIPT_DATE_UNVERIFIED"
    const val REFUND_REVERSAL = "REFUND_SETTLEMENT_REVERSAL"

    data class Entry(val paymentRef: String, val refundRef: String?, val amount: PaymentAmount)

    private val json = JsonMapper.builder().build()

    /** 调用方持有订单行锁。原 paidAt 及履约入账步骤独立保留。 */
    fun recordReceipt(
        outbox: OutboxEventRepository, order: OrderEntity, paymentRef: String, paidAt: Instant?, observedAt: Instant,
    ) {
        val orderId = requireNotNull(order.id)
        if (outbox.existsByAggregateTypeAndAggregateIdAndEventTypeAndStatus(
                "ORDER", orderId, RECEIPT, OutboxEvent.Status.ACKNOWLEDGED,
            ) || (paidAt == null && hasUndatedReceipt(outbox, orderId))
        ) return
        val type = if (paidAt == null) UNDATED_RECEIPT else RECEIPT
        outbox.save(event(orderId, type, Entry(paymentRef, null, PaymentAmount(order.totalAmount, order.currency)), paidAt ?: observedAt))
    }

    fun hasUndatedReceipt(outbox: OutboxEventRepository, orderId: Long): Boolean =
        outbox.existsByAggregateTypeAndAggregateIdAndEventTypeAndStatus(
            "ORDER", orderId, UNDATED_RECEIPT, OutboxEvent.Status.ACKNOWLEDGED,
        )

    fun event(orderId: Long, eventType: String, entry: Entry, observedAt: Instant): OutboxEvent =
        OutboxEvent(
            aggregateType = "ORDER", aggregateId = orderId, eventType = eventType,
            payload = json.writeValueAsString(mapOf(
                "paymentRef" to entry.paymentRef, "refundRef" to entry.refundRef,
                "amount" to entry.amount.value.toPlainString(), "currency" to entry.amount.currency,
            )),
            status = OutboxEvent.Status.ACKNOWLEDGED, acknowledgedAt = observedAt,
        )

    fun decode(event: OutboxEvent): Entry? = runCatching {
        val value = json.readTree(event.payload)
        val paymentRef = value.path("paymentRef").asString(null)?.takeIf(String::isNotBlank)
        val refundRef = value.path("refundRef").asString(null)?.takeIf(String::isNotBlank)
        val amount = PaymentAmount(
            requireNotNull(value.path("amount").asString(null)).toBigDecimal(),
            requireNotNull(value.path("currency").asString(null)),
        )
        require(amount.value.signum() > 0 && (event.eventType == REFUND_REVERSAL) == (refundRef != null))
        Entry(requireNotNull(paymentRef), refundRef, amount)
    }.getOrNull()
}
