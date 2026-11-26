package top.foxball.shopmall.service

import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import java.time.LocalDateTime
import java.time.ZoneId

enum class OrderStockMovementKind {
    ORDER_RESERVATION,
    ORDER_CANCELLATION,
    ORDER_TIMEOUT,
    PAYMENT_STOCK_RELEASE,
    REFUND_RESTOCK,
    DISPUTE_RESTOCK,
}

data class OrderStockMovement(
    val id: Long,
    val variantId: Long,
    val orderNo: String,
    val quantityChange: Int,
    val kind: OrderStockMovementKind,
    val createdAt: LocalDateTime,
) {
    companion object {
        const val AGGREGATE_TYPE = "SKU_INVENTORY"
        const val EVENT_TYPE = "ORDER_STOCK_MOVEMENT"
        private val mapper = JsonMapper()

        fun payload(orderNo: String, quantityChange: Int, kind: OrderStockMovementKind): String =
            mapper.writeValueAsString(mapOf("orderNo" to orderNo, "quantityChange" to quantityChange, "kind" to kind.name))

        fun from(event: OutboxEvent): OrderStockMovement {
            val data = mapper.readTree(event.payload)
            return OrderStockMovement(
                id = requireNotNull(event.id),
                variantId = event.aggregateId,
                orderNo = data.required("orderNo").asString(),
                quantityChange = data.required("quantityChange").asInt(),
                kind = OrderStockMovementKind.valueOf(data.required("kind").asString()),
                createdAt = LocalDateTime.ofInstant(requireNotNull(event.createdAt), ZoneId.systemDefault()),
            )
        }
    }
}
