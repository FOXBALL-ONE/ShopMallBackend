package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.OrderStockMovementKind
import java.time.Clock

@Service
class OrderTimeoutProcessor(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val productVariantRepository: ProductVariantRepository,
    private val paymentService: OrderPaymentService,
    private val eventPublisher: DomainEventPublisher,
    private val clock: Clock,
    private val checkoutCancellationGuard: CheckoutCancellationGuard,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun cancelExpired(orderId: Long) {
        var verifiedPayment = CheckoutPaymentReference(null, null)
        while (true) {
            val paymentToVerify = transactions.execute {
                val order = orderRepository.lockById(orderId) ?: return@execute null
                val now = clock.instant()
                val expiresAt = order.expiresAt ?: return@execute null
                if (order.status != OrderStatus.PENDING_PAYMENT || order.paymentStatus != OrderPaymentStatus.PENDING_PAYMENT ||
                    expiresAt.isAfter(now)
                ) return@execute null

                if (order.effectivePaymentProvider == "alipay") return@execute CheckoutPaymentReference(null, null, alipay = true)

                val payment = order.checkoutPaymentReference()
                if (payment != verifiedPayment) return@execute payment
                if (orderRepository.markExpiredUnpaidCancelled(orderId, now, "PAYMENT_TIMEOUT") == 0) return@execute null

                orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach { item ->
                    if (productVariantRepository.restock(item.variantId, item.quantity) == 1) {
                        eventPublisher.recordStockMovement(order.orderNo, item.variantId, item.quantity, OrderStockMovementKind.ORDER_TIMEOUT)
                    } else {
                        eventPublisher.recordRestockReview(order, item)
                    }
                }
                eventPublisher.publishInTx("ORDER", orderId, "TIMEOUT", "{\"orderId\":$orderId}")
                eventPublisher.publishInTx("ORDER", orderId, "CANCELLED", "{\"orderId\":$orderId}")
                paymentService.cancelOrRefund(order, "timeout-refund")
                null
            } ?: return
            if (paymentToVerify.alipay) {
                paymentService.cancelAlipayUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true)
                return
            }
            if (!checkoutCancellationGuard.canRelease(orderId, paymentToVerify.sessionId, paymentToVerify.paymentIntentId)) return
            verifiedPayment = paymentToVerify
        }
    }
}
