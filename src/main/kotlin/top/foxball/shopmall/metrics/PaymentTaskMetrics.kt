package top.foxball.shopmall.metrics

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.PaymentTaskScope
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** 定时聚合一次；抓取指标不访问数据库，也不使用任务或订单 ID 作为标签。 */
@Component
class PaymentTaskMetrics(
    private val repository: OutboxEventRepository,
    private val clock: Clock,
    registry: MeterRegistry,
) {
    private data class Snapshot(val failed: Long = 0, val oldestPendingAt: Instant? = null)

    private val snapshot = AtomicReference(Snapshot())

    init {
        Gauge.builder("shopmall.payment.tasks.failed", this) { it.snapshot.get().failed.toDouble() }
            .description("Payment outbox tasks in DEAD or NEEDS_REPLAY")
            .register(registry)
        Gauge.builder("shopmall.payment.tasks.pending.age", this) { metrics ->
            metrics.snapshot.get().oldestPendingAt?.let {
                Duration.between(it, metrics.clock.instant()).seconds.coerceAtLeast(0).toDouble()
            } ?: 0.0
        }
            .baseUnit("seconds")
            .description("Age of the oldest PENDING payment outbox task")
            .register(registry)
    }

    @Transactional(readOnly = true)
    @Scheduled(fixedDelayString = "\${shopmall.order.payment-task-metrics-delay-ms:15000}")
    fun refresh() {
        val counts = repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)
        snapshot.set(
            Snapshot(
                failed = counts.filter { it.status in PaymentTaskScope.failedStatuses }.sumOf { it.count },
                oldestPendingAt = counts.firstOrNull { it.status == OutboxEvent.Status.PENDING }?.oldestCreatedAt,
            ),
        )
    }
}
