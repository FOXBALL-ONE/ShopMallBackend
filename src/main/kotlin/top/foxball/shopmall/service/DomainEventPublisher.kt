package top.foxball.shopmall.service

import org.springframework.stereotype.Component
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import java.time.Instant

@Component
class DomainEventPublisher(
    private val repository: OutboxEventRepository,
) {
    fun publishInTx(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
        payload: String,
    ): OutboxEvent = repository.save(
        OutboxEvent(
            aggregateType = aggregateType,
            aggregateId = aggregateId,
            eventType = eventType,
            payload = payload,
        ),
    )

    fun recordStockMovement(orderNo: String, variantId: Long, quantityChange: Int, kind: OrderStockMovementKind) {
        repository.save(
            OutboxEvent(
                aggregateType = OrderStockMovement.AGGREGATE_TYPE,
                aggregateId = variantId,
                eventType = OrderStockMovement.EVENT_TYPE,
                payload = OrderStockMovement.payload(orderNo, quantityChange, kind),
                status = OutboxEvent.Status.ACKNOWLEDGED,
                acknowledgedAt = Instant.now(),
            ),
        )
    }

    fun recordRestockReview(
        order: OrderEntity,
        item: OrderItem,
        quantity: Int = item.quantity,
        errorCode: String = PaymentInventoryReview.ERROR_CODE,
    ) {
        val orderId = requireNotNull(order.id)
        val review = PaymentInventoryReview(orderId, order.orderNo, item.id, item.variantId, quantity, PaymentInventoryOperation.RESTOCK)
        repository.save(
            OutboxEvent(
                aggregateType = "ORDER",
                aggregateId = orderId,
                eventType = PaymentInventoryReview.EVENT_TYPE,
                payload = review.encode(),
                status = OutboxEvent.Status.NEEDS_REPLAY,
                lastErrorCode = errorCode,
            ),
        )
    }
}
