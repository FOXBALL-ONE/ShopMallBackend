package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import java.time.Clock

@Service
@Transactional(propagation = Propagation.MANDATORY)
class PaymentInventoryService(
    private val orderItemRepository: OrderItemRepository,
    private val productVariantRepository: ProductVariantRepository,
    private val shipmentRepository: ShipmentRepository,
    private val shipmentItemRepository: ShipmentItemRepository,
    private val outboxRepository: OutboxEventRepository,
    private val eventPublisher: DomainEventPublisher,
    private val carrierRegistry: CarrierRegistry,
    private val clock: Clock,
) {
    /** 订单已加锁，运单锁顺序与发货、物流轨迹和远程面单回填一致。 */
    fun applyFullRefund(order: OrderEntity, wasCollected: Boolean) =
        closeFulfillment(order, wasCollected, REFUND_CANCEL_REASON, REFUND_CANCEL_ERROR)

    fun applyFullDisputeLoss(order: OrderEntity, wasCollected: Boolean) =
        closeFulfillment(order, wasCollected, STRIPE_CHARGEBACK_LOST, "全额拒付，待确认承运商面单已作废")

    private fun closeFulfillment(order: OrderEntity, wasCollected: Boolean, reason: String, pendingMessage: String) {
        val orderId = requireNotNull(order.id)
        val shipments = shipmentRepository.lockAllByOrderId(orderId)
        val dispatched = shipments.filter {
            it.shippedAt != null || it.deliveredAt != null || it.status in dispatchedStatuses
        }
        val dispatchedIds = dispatched.map { requireNotNull(it.id) }.toSet()
        val dispatchedItems = if (dispatchedIds.isEmpty()) {
            emptyList()
        } else {
            shipmentItemRepository.findAllByShipment_IdInOrderByShipment_IdAscIdAsc(dispatchedIds)
        }
        val shippedQuantities = dispatchedItems.groupingBy(ShipmentItem::orderItemId)
            .fold(0L) { total, item -> total + item.quantity }
        // 老订单可能只记录整单发货状态，缺少可核对的运单行。
        val shippedWithoutDetails = if (dispatchedIds.isEmpty()) {
            order.shippedAt != null || order.deliveredAt != null ||
                order.refundPreviousStatus in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
        } else {
            !dispatchedItems.mapNotNull { it.shipment?.id }.toSet().containsAll(dispatchedIds)
        }
        for (shipment in shipments) {
            val shipmentId = requireNotNull(shipment.id)
            if (shipmentId in dispatchedIds || shipment.status !in activeLabelStatuses) continue
            val carrier = carrierRegistry.find(shipment.carrierCode)
            val needsRemoteCancel = carrier?.capabilities?.remoteLabel ?: (shipment.carrierCode != CarrierCode.MANUAL)
            shipment.cancelReason = reason
            if (needsRemoteCancel || shipment.status == ShipmentStatus.CANCEL_PENDING) {
                shipment.status = ShipmentStatus.CANCEL_PENDING
                shipment.lastTrackError = pendingMessage
                eventPublisher.publishInTx("SHIPMENT", shipmentId, "SHIPMENT_CANCEL_REQUESTED", """{"shipmentId":$shipmentId}""")
            } else {
                shipment.status = ShipmentStatus.CANCELLED
                shipmentItemRepository.releaseAllocatedByShipmentId(shipmentId, clock.instant(), reason)
                eventPublisher.publishInTx("SHIPMENT", shipmentId, "SHIPMENT_CANCELLED", """{"shipmentId":$shipmentId}""")
            }
        }
        for (item in orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId)) {
            val dispatchedQuantity = shippedQuantities[item.id] ?: 0L
            val unshippedQuantity = (item.quantity - dispatchedQuantity).coerceAtLeast(0).toInt()
            if (unshippedQuantity > 0 && !shippedWithoutDetails) {
                account(order, item, PaymentInventoryOperation.RESTOCK, unshippedQuantity)
            }
            if (wasCollected) account(order, item, PaymentInventoryOperation.DECREMENT_SALES)
        }
    }

    fun account(
        order: OrderEntity,
        item: OrderItem,
        operation: PaymentInventoryOperation,
        quantity: Int = item.quantity,
    ) {
        val changed = when (operation) {
            PaymentInventoryOperation.RESTOCK -> productVariantRepository.restock(item.variantId, quantity)
            PaymentInventoryOperation.INCREMENT_SALES -> productVariantRepository.incrementSales(item.variantId, quantity)
            PaymentInventoryOperation.DECREMENT_SALES -> productVariantRepository.decrementSales(item.variantId, quantity)
        }
        if (changed != 0) return

        val orderId = requireNotNull(order.id)
        val review = PaymentInventoryReview(orderId, order.orderNo, item.id, item.variantId, quantity, operation)
        logger.error("Payment inventory review required: order={}, variant={}, operation={}", order.orderNo, item.variantId, operation)
        outboxRepository.save(
            OutboxEvent(
                aggregateType = "ORDER",
                aggregateId = orderId,
                eventType = PaymentInventoryReview.EVENT_TYPE,
                payload = review.encode(),
                status = OutboxEvent.Status.NEEDS_REPLAY,
                lastErrorCode = PaymentInventoryReview.ERROR_CODE,
            ),
        )
    }

    companion object {
        const val REFUND_CANCEL_REASON = "ORDER_FULLY_REFUNDED"
        const val REFUND_CANCEL_ERROR = "全额退款，待确认承运商面单已作废"
        private val logger = LoggerFactory.getLogger(PaymentInventoryService::class.java)
        private val dispatchedStatuses = setOf(ShipmentStatus.IN_TRANSIT, ShipmentStatus.OUT_FOR_DELIVERY, ShipmentStatus.DELIVERED)
        private val activeLabelStatuses = setOf(ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED, ShipmentStatus.CANCEL_PENDING)
    }
}
