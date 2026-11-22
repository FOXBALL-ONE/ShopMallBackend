package top.foxball.shopmall.metrics

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskStatusCount
import top.foxball.shopmall.service.PaymentTaskScope
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals

class PaymentTaskMetricsTest {
    @Test
    fun `gauges report payment failures and oldest pending age and reset when drained`() {
        val repository = mock(OutboxEventRepository::class.java)
        val now = Instant.parse("2026-11-21T08:09:10Z")
        val registry = SimpleMeterRegistry()
        val metrics = PaymentTaskMetrics(repository, Clock.fixed(now, ZoneOffset.UTC), registry)
        `when`(repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)).thenReturn(
            listOf(
                count(OutboxEvent.Status.DEAD, 2, now.minusSeconds(500)),
                count(OutboxEvent.Status.NEEDS_REPLAY, 3, now.minusSeconds(400)),
                count(OutboxEvent.Status.PENDING, 7, now.minusSeconds(120)),
                count(OutboxEvent.Status.SENT, 9, now.minusSeconds(900)),
            ),
        )

        metrics.refresh()

        assertEquals(5.0, registry.get("shopmall.payment.tasks.failed").gauge().value())
        assertEquals(120.0, registry.get("shopmall.payment.tasks.pending.age").gauge().value())
        assertEquals("seconds", registry.get("shopmall.payment.tasks.pending.age").gauge().id.baseUnit)
        // 多次抓取不重复访问数据库。
        registry.get("shopmall.payment.tasks.failed").gauge().value()
        verify(repository, times(1)).summarizePaymentTasks(PaymentTaskScope.orderEventTypes)

        `when`(repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)).thenReturn(emptyList())
        metrics.refresh()
        assertEquals(0.0, registry.get("shopmall.payment.tasks.failed").gauge().value())
        assertEquals(0.0, registry.get("shopmall.payment.tasks.pending.age").gauge().value())
    }

    @Test
    fun `future creation time never produces negative pending age`() {
        val repository = mock(OutboxEventRepository::class.java)
        val now = Instant.parse("2026-11-21T08:09:10Z")
        val registry = SimpleMeterRegistry()
        val metrics = PaymentTaskMetrics(repository, Clock.fixed(now, ZoneOffset.UTC), registry)
        `when`(repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes))
            .thenReturn(listOf(count(OutboxEvent.Status.PENDING, 1, now.plusSeconds(60))))

        metrics.refresh()

        assertEquals(0.0, registry.get("shopmall.payment.tasks.pending.age").gauge().value())
    }

    private fun count(
        status: OutboxEvent.Status,
        count: Long,
        oldest: Instant,
    ): PaymentTaskStatusCount = object : PaymentTaskStatusCount {
        override val status = status
        override val count = count
        override val oldestCreatedAt = oldest
    }
}
