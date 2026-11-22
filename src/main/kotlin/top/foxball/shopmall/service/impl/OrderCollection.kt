package top.foxball.shopmall.service.impl

import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.PaymentInventoryOperation
import java.time.Instant

internal fun recordOrderCollection(
    order: OrderEntity,
    paidAt: Instant,
    orders: OrderRepository,
    items: OrderItemRepository,
    inventory: PaymentInventoryService,
    events: DomainEventPublisher,
): Boolean {
    if (order.status != OrderStatus.PENDING_PAYMENT ||
        order.paymentStatus !in setOf(OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING)
    ) return false
    val orderId = requireNotNull(order.id)
    order.status = OrderStatus.PAID
    order.paymentStatus = OrderPaymentStatus.PAID
    order.paidAt = paidAt
    order.paymentCancellationPending = false
    orders.saveAndFlush(order)
    items.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
        inventory.account(order, it, PaymentInventoryOperation.INCREMENT_SALES)
    }
    events.publishInTx("ORDER", orderId, "PAID", """{"orderId":$orderId}""")
    return true
}
