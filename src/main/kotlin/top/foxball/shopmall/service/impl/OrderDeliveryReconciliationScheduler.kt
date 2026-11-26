package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.ShipmentService

@Component
class OrderDeliveryReconciliationScheduler(
    private val orderRepository: OrderRepository,
    private val shipmentService: ShipmentService,
) {
    private var afterOrderId = 0L

    @Scheduled(fixedDelayString = "\${shopmall.logistics.reconciliation-delay-ms:60000}")
    fun reconcile() {
        val orderIds = orderRepository.findIdsByStatusAfter(OrderStatus.SHIPPED, afterOrderId, page)
        for (orderId in orderIds) {
            try {
                shipmentService.reconcileOrderDelivery(orderId)
            } catch (ex: Exception) {
                logger.warn("Delivery reconciliation failed for order {}", orderId, ex)
            }
        }
        afterOrderId = if (orderIds.size == page.pageSize) orderIds.last() else 0L
    }

    private companion object {
        val logger = LoggerFactory.getLogger(OrderDeliveryReconciliationScheduler::class.java)
        val page = PageRequest.of(0, 50)
    }
}
