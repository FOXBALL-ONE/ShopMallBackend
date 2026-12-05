package top.foxball.shopmall.service.orderreceipt

import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.DomainEventPublisher
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

@Component
class OrderAutoReceiptScheduler(
    private val orders: OrderRepository,
    private val settings: OrderAutoReceiptSettingsService,
    private val schedules: OrderAutoReceiptScheduleService,
    private val eventPublisher: DomainEventPublisher,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private var afterId = 0L
    private var scanUpperId: Long? = null

    @Scheduled(fixedDelay = 60_000)
    @Synchronized
    fun scan() {
        val policies = try {
            settings.loadPolicies()
        } catch (ex: Exception) {
            logger.warn("Skipping automatic receipt scan because policies are unavailable", ex)
            return
        }
        val firstPolicy = policies.firstOrNull() ?: return
        val firstEligible = firstPolicy.effectiveFrom.toInstant(ZoneOffset.UTC)
        val latestEligible = clock.instant().minus(policies.minOf { it.autoReceiptDays }.toLong(), ChronoUnit.DAYS)
        if (latestEligible < firstEligible) return

        // End each cycle at a fixed ID so new orders cannot indefinitely defer revisiting held orders.
        val upperId = scanUpperId ?: orders.findAutoReceiptScanUpperId() ?: return
        scanUpperId = upperId
        val ids = orders.findAutoReceiptCandidateIds(afterId, upperId, firstEligible, latestEligible, page)
        for (orderId in ids) {
            try {
                transactions.executeWithoutResult {
                    val order = orders.lockById(orderId) ?: return@executeWithoutResult
                    if (order.status != OrderStatus.DELIVERED) return@executeWithoutResult
                    val earliestAt = schedules.earliestAt(order, policies) ?: return@executeWithoutResult
                    val now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
                    if (now < earliestAt || schedules.waitingReason(order) != null) return@executeWithoutResult
                    orders.completeDeliveredOrder(orderId, eventPublisher)
                }
            } catch (ex: Exception) {
                logger.warn("Automatic receipt failed for order {}", orderId, ex)
            }
        }
        if (ids.size < page.pageSize || ids.last() == upperId) {
            afterId = 0
            scanUpperId = null
        } else {
            afterId = ids.last()
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(OrderAutoReceiptScheduler::class.java)
        val page = PageRequest.of(0, 50)
    }
}

/** Both receipt paths hold the order row lock and publish in the same transaction as the transition. */
internal fun OrderRepository.completeDeliveredOrder(orderId: Long, publisher: DomainEventPublisher): Boolean {
    if (transitionStatus(orderId, OrderStatus.DELIVERED, OrderStatus.COMPLETED) != 1) return false
    publisher.publishInTx("ORDER", orderId, "COMPLETED", "{\"orderId\":$orderId}")
    return true
}
