package top.foxball.shopmall.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.Instant

data class FulfillmentSummary(
    val orderItemCount: Long,
    val fullyAllocatedOrderItemCount: Long,
    val nonDeliveredAllocatedShipmentCount: Long,
    val maxAllocatedShipmentDeliveredAt: Instant?,
)

@Repository
class FulfillmentQueryRepository(
    private val jdbcTemplate: JdbcTemplate,
) {
    fun summarize(orderId: Long): FulfillmentSummary = jdbcTemplate.queryForObject(
        """
        WITH allocated AS (
            SELECT si.order_item_id, si.quantity, s.id AS shipment_id, s.status, s.delivered_at
            FROM order_items oi
            JOIN shipment_items si ON si.order_item_id = oi.id
            JOIN shipments s ON s.id = si.shipment_id AND s.order_id = oi.order_id
            WHERE oi.order_id = ? AND (
                si.allocation_status = 'ALLOCATED' OR s.shipped_at IS NOT NULL OR s.delivered_at IS NOT NULL
                OR s.status IN ('IN_TRANSIT', 'OUT_FOR_DELIVERY', 'DELIVERED')
            )
        )
        SELECT
            (SELECT COUNT(*) FROM order_items oi WHERE oi.order_id = ?) AS order_item_count,
            (SELECT COUNT(*) FROM order_items oi WHERE oi.order_id = ? AND oi.quantity <= (
                SELECT SUM(a.quantity) FROM allocated a WHERE a.order_item_id = oi.id
            )) AS fully_allocated_count,
            (SELECT COUNT(DISTINCT a.shipment_id) FROM allocated a
                WHERE a.status NOT IN ('DELIVERED', 'DELETED') OR a.delivered_at IS NULL) AS non_delivered_count,
            (SELECT MAX(a.delivered_at) FROM allocated a) AS max_delivered_at
        """.trimIndent(),
        { rs, _ ->
            FulfillmentSummary(
                orderItemCount = rs.getLong("order_item_count"),
                fullyAllocatedOrderItemCount = rs.getLong("fully_allocated_count"),
                nonDeliveredAllocatedShipmentCount = rs.getLong("non_delivered_count"),
                maxAllocatedShipmentDeliveredAt = rs.getTimestamp("max_delivered_at")?.toInstant(),
            )
        },
        orderId,
        orderId,
        orderId,
    )
}
