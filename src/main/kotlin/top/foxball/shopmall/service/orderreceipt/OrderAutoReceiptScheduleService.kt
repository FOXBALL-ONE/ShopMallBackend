package top.foxball.shopmall.service.orderreceipt

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.repository.FulfillmentQueryRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.impl.hasUnverifiedAlipayRefundEvidence
import java.time.LocalDateTime
import java.time.ZoneOffset

data class OrderAutoReceiptSchedule(val earliestAt: LocalDateTime, val waitingReason: OrderAutoReceiptWaitingReason?)

enum class OrderAutoReceiptWaitingReason { DELIVERY, AFTER_SALES }

@Service
class OrderAutoReceiptScheduleService(
    private val settings: OrderAutoReceiptSettingsService,
    private val fulfillment: FulfillmentQueryRepository,
    private val orderItems: OrderItemRepository,
    private val shipmentItems: ShipmentItemRepository,
    private val tickets: SupportTicketRepository,
    private val outbox: OutboxEventRepository,
) {
    fun scheduleFor(order: OrderEntity): OrderAutoReceiptSchedule? {
        if (!isApplicable(order)) return null
        return try {
            val earliestAt = earliestAt(order, settings.loadPolicies()) ?: return null
            OrderAutoReceiptSchedule(earliestAt, waitingReason(order))
        } catch (ex: Exception) {
            logger.warn("Could not read automatic receipt schedule for order {}", order.id, ex)
            null
        }
    }

    internal fun earliestAt(order: OrderEntity, policies: List<OrderAutoReceiptPolicy>): LocalDateTime? {
        if (!isApplicable(order)) return null
        val createdAt = LocalDateTime.ofInstant(order.createdAt ?: return null, ZoneOffset.UTC)
        val policy = policies.lastOrNull { it.effectiveFrom <= createdAt } ?: return null
        return createdAt.plusDays(policy.autoReceiptDays.toLong())
    }

    internal fun waitingReason(order: OrderEntity): OrderAutoReceiptWaitingReason? {
        val orderId = requireNotNull(order.id)
        if (
            order.status == OrderStatus.REFUNDING || order.paymentStatus !in collectedPayments ||
            order.paymentCancellationPending || order.refundInventoryApplied ||
            (order.refundedAmount.signum() > 0 && order.refundedAmount >= order.totalAmount) ||
            order.hasUnverifiedAlipayRefundEvidence() || order.alipayNoticePendingAt != null ||
            outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, PaymentDisputeCase.EVENT_TYPE)
                .any { it.status != OutboxEvent.Status.ACKNOWLEDGED } ||
            tickets.existsByOrder_IdAndServiceTypeAndStatusIn(orderId, SupportServiceType.AFTER_SALES, activeTicketStatuses)
        ) {
            return OrderAutoReceiptWaitingReason.AFTER_SALES
        }

        if (order.status != OrderStatus.DELIVERED || order.deliveredAt == null) {
            return OrderAutoReceiptWaitingReason.DELIVERY
        }
        val summary = fulfillment.summarize(orderId)
        if (summary.orderItemCount == 0L || summary.orderItemCount != summary.fullyAllocatedOrderItemCount ||
            summary.nonDeliveredAllocatedShipmentCount != 0L || summary.maxAllocatedShipmentDeliveredAt == null
        ) {
            return OrderAutoReceiptWaitingReason.DELIVERY
        }

        // The delivery summary tolerates over-allocation. Require exact line quantities for automatic completion.
        val items = orderItems.findAllByOrder_IdOrderByVariantIdAsc(orderId)
        if (items.size.toLong() != summary.orderItemCount) return OrderAutoReceiptWaitingReason.DELIVERY
        val allocations = shipmentItems.findActiveAllocations(items.map { requireNotNull(it.id) })
            .associate { it.orderItemId to it.allocatedQuantity }
        return if (items.all { allocations[it.id] == it.quantity.toLong() }) null else OrderAutoReceiptWaitingReason.DELIVERY
    }

    private fun isApplicable(order: OrderEntity): Boolean =
        order.id != null && order.createdAt != null && order.paidAt != null &&
            order.status in applicableStatuses && order.paymentStatus in applicablePayments

    private companion object {
        val logger = LoggerFactory.getLogger(OrderAutoReceiptScheduleService::class.java)
        val applicableStatuses = setOf(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.REFUNDING)
        val collectedPayments = setOf(OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED)
        val applicablePayments = collectedPayments + setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED)
        val activeTicketStatuses = setOf(SupportTicketStatus.OPEN, SupportTicketStatus.IN_PROGRESS)
    }
}
