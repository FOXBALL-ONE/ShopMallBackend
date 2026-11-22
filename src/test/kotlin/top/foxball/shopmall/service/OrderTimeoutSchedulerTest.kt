package top.foxball.shopmall.service

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageRequest
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.impl.OrderTimeoutProcessor
import top.foxball.shopmall.service.impl.OrderTimeoutScheduler
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals

class OrderTimeoutSchedulerTest {
    private val repository = mock(OrderRepository::class.java)
    private val processor = mock(OrderTimeoutProcessor::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-11-22T08:00:00Z"), ZoneOffset.UTC)
    private val registry = SimpleMeterRegistry()
    private val scheduler = OrderTimeoutScheduler(repository, processor, clock, registry)

    @Test
    fun `failed timeout is backed off and does not consume the next fixed batch`() {
        `when`(repository.findExpiredPendingIdsAfter(clock.instant(), 0L, pageable = PageRequest.of(0, 50)))
            .thenReturn(listOf(1L, 2L))
        `when`(repository.findExpiredPendingIdsAfter(clock.instant(), 2L, pageable = PageRequest.of(0, 50)))
            .thenReturn(emptyList())
        `when`(repository.findExpiredPendingIdsAfterExcluding(
            clock.instant(), 0L, setOf(1L), pageable = PageRequest.of(0, 50),
        ))
            .thenReturn(listOf(2L, 3L))
        `when`(repository.findExpiredPendingIdsAfterExcluding(
            clock.instant(), 3L, setOf(1L), pageable = PageRequest.of(0, 50),
        ))
            .thenReturn(emptyList())
        org.mockito.Mockito.doThrow(IllegalStateException("bad order"))
            .`when`(processor).cancelExpired(1L)

        scheduler.cancelExpiredOrders()
        scheduler.cancelExpiredOrders()

        verify(processor, org.mockito.Mockito.times(2)).cancelExpired(2L)
        verify(processor).cancelExpired(3L)
        verify(processor).cancelExpired(1L)
        assertEquals(1.0, registry.get("shopmall.order.timeout.failures").counter().count())
        assertEquals(1.0, registry.get("shopmall.order.timeout.skipped").counter().count())
    }
}
