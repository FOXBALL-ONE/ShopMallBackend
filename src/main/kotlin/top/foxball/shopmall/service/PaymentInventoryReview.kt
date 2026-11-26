package top.foxball.shopmall.service

import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.OutboxEvent

enum class PaymentInventoryOperation { RESTOCK, INCREMENT_SALES, DECREMENT_SALES }

data class PaymentInventoryReview(
    val orderId: Long,
    val orderNo: String?,
    val orderItemId: Long?,
    val variantId: Long,
    val quantity: Int,
    val operation: PaymentInventoryOperation,
) {
    fun encode(): String = mapper.writeValueAsString(this)

    companion object {
        const val EVENT_TYPE = "PAYMENT_INVENTORY_REVIEW"
        const val ERROR_CODE = "PAYMENT_INVENTORY_REVIEW_REQUIRED"
        const val CARRIER_CUSTODY_ERROR = "PAYMENT_INVENTORY_CARRIER_CUSTODY_UNCONFIRMED"
        private val mapper = JsonMapper()

        // 人工结案在同一时刻登记确认和操作员，兼容旧版本中仅投递确认的事件。
        fun isResolved(event: OutboxEvent): Boolean =
            event.status == OutboxEvent.Status.ACKNOWLEDGED &&
                event.lastReplayedAt != null && event.lastReplayedBy != null

        fun decodeOrNull(payload: String, aggregateId: Long): PaymentInventoryReview? = runCatching {
            val data = mapper.readTree(payload)
            val orderId = data.path("orderId")
            val variantId = data.path("variantId")
            val quantity = data.path("quantity")
            require(orderId.isIntegralNumber && orderId.canConvertToLong() && orderId.asLong() == aggregateId)
            require(variantId.isIntegralNumber && variantId.canConvertToLong() && variantId.asLong() > 0)
            require(quantity.isIntegralNumber && quantity.canConvertToInt() && quantity.asInt() > 0)
            PaymentInventoryReview(
                orderId = aggregateId,
                orderNo = data.path("orderNo").takeIf { it.isString }?.asString(),
                orderItemId = data.path("orderItemId")
                    .takeIf { it.isIntegralNumber && it.canConvertToLong() && it.asLong() > 0 }?.asLong(),
                variantId = variantId.asLong(),
                quantity = quantity.asInt(),
                operation = PaymentInventoryOperation.valueOf(data.path("operation").asString()),
            )
        }.getOrNull()
    }
}
