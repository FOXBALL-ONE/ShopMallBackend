package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.AllocationStatus
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.NormalizedTrackingStatus
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.hasRemoteLabelEvidence
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.ShipmentTrackRepository
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderStockMovementKind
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
    private val shipmentTrackRepository: ShipmentTrackRepository,
    private val outboxRepository: OutboxEventRepository,
    private val eventPublisher: DomainEventPublisher,
    private val carrierRegistry: CarrierRegistry,
    private val clock: Clock,
) {
    /** 订单已加锁，运单锁顺序与发货、物流轨迹和远程面单回填一致。 */
    fun applyFullRefund(order: OrderEntity, wasCollected: Boolean) {
        closeFulfillment(order, wasCollected, REFUND_CANCEL_REASON, REFUND_CANCEL_ERROR)
    }

    fun applyFullDisputeLoss(order: OrderEntity, wasCollected: Boolean) =
        closeFulfillment(order, wasCollected, STRIPE_CHARGEBACK_LOST, "全额拒付，待确认承运商面单已作废")

    private fun closeFulfillment(order: OrderEntity, wasCollected: Boolean, reason: String, pendingMessage: String) {
        val orderId = requireNotNull(order.id)
        val shipments = shipmentRepository.lockAllByOrderId(orderId)
        val shipmentIds = shipments.map { requireNotNull(it.id) }
        val physicalTrackIds = if (shipmentIds.isEmpty()) emptySet() else {
            shipmentTrackRepository.findShipmentIdsWithStatuses(shipmentIds, physicalTrackingStatuses).toSet()
        }
        val dispatchedIds = shipments.filter {
            it.shippedAt != null || it.deliveredAt != null || it.status in dispatchedStatuses || it.id in physicalTrackIds
        }.map { requireNotNull(it.id) }.toSet()
        val allShipmentItems = if (shipmentIds.isEmpty()) emptyList() else {
            shipmentItemRepository.findAllByShipment_IdInOrderByShipment_IdAscIdAsc(shipmentIds)
        }
        val dispatchedItems = allShipmentItems.filter { it.shipment?.id in dispatchedIds }
        val shippedQuantities = dispatchedItems.groupingBy(ShipmentItem::orderItemId)
            .fold(0L) { total, item -> total + item.quantity }
        // 老订单可能只记录整单发货状态，缺少可核对的运单行。
        val shippedWithoutDetails = if (dispatchedIds.isEmpty()) {
            order.shippedAt != null || order.deliveredAt != null ||
                order.refundPreviousStatus in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED) ||
                (order.status == OrderStatus.DELETED && order.deletedPreviousStatus in setOf(
                    OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED,
                ))
        } else {
            !dispatchedItems.mapNotNull { it.shipment?.id }.toSet().containsAll(dispatchedIds)
        }
        val releasedRemoteLabelIds = shipments.filter {
            it.id !in dispatchedIds && it.status in cancellationHistoryStatuses && it.hasRemoteLabelEvidence()
        }.map { requireNotNull(it.id) }.toSet()
        val remoteCancellationIds = mutableSetOf<Long>()
        for (shipment in shipments) {
            val shipmentId = requireNotNull(shipment.id)
            if (shipmentId in dispatchedIds || shipment.status !in activeLabelStatuses) continue
            val carrier = carrierRegistry.find(shipment.carrierCode)
            val needsRemoteCancel = carrier?.capabilities?.remoteLabel ?: (shipment.carrierCode != CarrierCode.MANUAL)
            shipment.cancelReason = reason
            if (needsRemoteCancel || shipment.status == ShipmentStatus.CANCEL_PENDING) {
                shipment.status = ShipmentStatus.CANCEL_PENDING
                shipment.lastTrackError = pendingMessage
                remoteCancellationIds.add(shipmentId)
                eventPublisher.publishInTx("SHIPMENT", shipmentId, "SHIPMENT_CANCEL_REQUESTED", """{"shipmentId":$shipmentId}""")
            } else {
                shipment.status = ShipmentStatus.CANCELLED
                shipmentItemRepository.releaseAllocatedByShipmentId(shipmentId, clock.instant(), reason)
                eventPublisher.publishInTx("SHIPMENT", shipmentId, "SHIPMENT_CANCELLED", """{"shipmentId":$shipmentId}""")
            }
        }
        // 面单作废结果不能证明承运商未揽收，已分配的货品由管理员核对实物后处理。
        val uncertainQuantities = allShipmentItems.filter {
            val shipmentId = it.shipment?.id
            (shipmentId in remoteCancellationIds && it.allocationStatus == AllocationStatus.ALLOCATED) ||
                (shipmentId in releasedRemoteLabelIds && it.allocationStatus == AllocationStatus.RELEASED)
        }.groupingBy(ShipmentItem::orderItemId).fold(0L) { total, item -> total + item.quantity }
        for (item in orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId)) {
            val dispatchedQuantity = shippedQuantities[item.id] ?: 0L
            val unshippedQuantity = (item.quantity - dispatchedQuantity).coerceAtLeast(0).toInt()
            // 同一订单行可能改配多次，累计核查数量上限为尚无发货证据的件数。
            val uncertainQuantity = minOf(uncertainQuantities[item.id] ?: 0L, unshippedQuantity.toLong()).toInt()
            if (uncertainQuantity > 0) {
                eventPublisher.recordRestockReview(order, item, uncertainQuantity, PaymentInventoryReview.CARRIER_CUSTODY_ERROR)
            }
            val immediatelyRestockable = unshippedQuantity - uncertainQuantity
            if (immediatelyRestockable > 0 && !shippedWithoutDetails) {
                account(
                    order, item, PaymentInventoryOperation.RESTOCK, immediatelyRestockable,
                    if (reason == REFUND_CANCEL_REASON) OrderStockMovementKind.REFUND_RESTOCK
                    else OrderStockMovementKind.DISPUTE_RESTOCK,
                )
            }
            if (wasCollected) account(order, item, PaymentInventoryOperation.DECREMENT_SALES)
        }
    }

    fun account(
        order: OrderEntity,
        item: OrderItem,
        operation: PaymentInventoryOperation,
        quantity: Int = item.quantity,
        stockMovementKind: OrderStockMovementKind = OrderStockMovementKind.PAYMENT_STOCK_RELEASE,
    ) {
        val changed = when (operation) {
            PaymentInventoryOperation.RESTOCK -> productVariantRepository.restock(item.variantId, quantity)
            PaymentInventoryOperation.INCREMENT_SALES -> productVariantRepository.incrementSales(item.variantId, quantity)
            PaymentInventoryOperation.DECREMENT_SALES -> productVariantRepository.decrementSales(item.variantId, quantity)
        }
        if (changed != 0) {
            if (operation == PaymentInventoryOperation.RESTOCK) {
                eventPublisher.recordStockMovement(order.orderNo, item.variantId, quantity, stockMovementKind)
            }
            return
        }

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
        private val physicalTrackingStatuses = setOf(
            NormalizedTrackingStatus.IN_TRANSIT,
            NormalizedTrackingStatus.OUT_FOR_DELIVERY,
            NormalizedTrackingStatus.DELIVERED,
        )
        private val cancellationHistoryStatuses = setOf(ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED, ShipmentStatus.DELETED)
        private val activeLabelStatuses = setOf(ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED, ShipmentStatus.CANCEL_PENDING)
    }
}
