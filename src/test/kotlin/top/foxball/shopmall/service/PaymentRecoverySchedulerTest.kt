package top.foxball.shopmall.service

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.dao.CannotAcquireLockException
import org.springframework.data.domain.PageRequest
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.impl.PaymentRecoveryScheduler
import top.foxball.shopmall.support.NoOpTransactionManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals

class PaymentRecoverySchedulerTest {
    @Test
    fun `error recording failure allows the next reconciliation to complete`() {
        val orders = mock(OrderRepository::class.java)
        val payments = mock(OrderPaymentService::class.java)
        val clock = Clock.fixed(Instant.parse("2026-11-29T08:00:00Z"), ZoneOffset.UTC)
        `when`(orders.findPaymentRecoveryIds(0L, PageRequest.of(0, 50))).thenReturn(listOf(41L, 42L))
        doThrow(IllegalStateException("provider temporarily unavailable")).`when`(payments).reconcilePayment(41L)
        `when`(orders.lockById(41L)).thenThrow(CannotAcquireLockException("order row lock unavailable"))

        val registry = SimpleMeterRegistry()
        try {
            val scheduler = PaymentRecoveryScheduler(orders, payments, clock, NoOpTransactionManager(), registry)

            scheduler.reconcile()

            verify(payments).reconcilePayment(42L)
            assertEquals(1.0, registry.get("shopmall.payment.reconciliation.failures").counter().count())
            assertEquals(1.0, registry.get("shopmall.payment.reconciliation.successes").counter().count())
        } finally {
            registry.close()
        }
    }
}
