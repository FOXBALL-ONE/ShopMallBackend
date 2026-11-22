package top.foxball.shopmall.service.impl

import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import top.foxball.shopmall.repository.OrderRepository
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

@Component
class OrderTimeoutScheduler(
    private val orderRepository: OrderRepository,
    private val processor: OrderTimeoutProcessor,
    private val clock: Clock,
    registry: MeterRegistry? = null,
) {
    private val retryAtByOrderId = ConcurrentHashMap<Long, Instant>()
    private val failureCounts = ConcurrentHashMap<Long, Int>()
    private val failures = registry?.counter("shopmall.order.timeout.failures")
    private val skipped = registry?.counter("shopmall.order.timeout.skipped")

    @Scheduled(fixedDelayString = "\${shopmall.order.timeout-scan-delay-ms:60000}")
    fun cancelExpiredOrders() {
        // 以订单 ID 游标分页，坏单失败后仍能继续处理同一轮中的后续订单。
        // 仅扫描订单和支付状态均为 PENDING_PAYMENT 且 expiresAt <= 当前时间的订单，PROCESSING 不参与超时取消。
        val now = clock.instant()
        val blocked = retryAtByOrderId.filterValues { it.isAfter(now) }.keys
        if (blocked.isNotEmpty()) skipped?.increment(blocked.size.toDouble())
        var afterId = 0L
        while (true) {
            val orderIds = if (blocked.isEmpty()) {
                orderRepository.findExpiredPendingIdsAfter(
                    now,
                    afterId,
                    pageable = PageRequest.of(0, TIMEOUT_BATCH_SIZE),
                )
            } else {
                orderRepository.findExpiredPendingIdsAfterExcluding(
                    now,
                    afterId,
                    excludedIds = blocked,
                    pageable = PageRequest.of(0, TIMEOUT_BATCH_SIZE),
                )
            }
            if (orderIds.isEmpty()) return
            orderIds.forEach { orderId ->
                try {
                    processor.cancelExpired(orderId)
                    retryAtByOrderId.remove(orderId)
                    failureCounts.remove(orderId)
                } catch (ex: Exception) {
                    val failuresForOrder = failureCounts.merge(orderId, 1, Int::plus) ?: 1
                    retryAtByOrderId[orderId] = now.plusSeconds(
                        (1L shl failuresForOrder.coerceIn(1, 8)).coerceAtMost(MAX_RETRY_DELAY_SECONDS),
                    )
                    failures?.increment()
                    logger.error("Failed to cancel expired order {}", orderId, ex)
                }
            }
            afterId = orderIds.last()
        }
    }

    private companion object {
        const val TIMEOUT_BATCH_SIZE = 50
        const val MAX_RETRY_DELAY_SECONDS = 300L

        val logger = LoggerFactory.getLogger(OrderTimeoutScheduler::class.java)
    }
}
