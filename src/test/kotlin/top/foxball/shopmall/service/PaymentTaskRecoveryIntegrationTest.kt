package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.service.impl.PaymentTaskServiceImpl
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest
@ActiveProfiles("test")
@Import(PaymentTaskServiceImpl::class, PaymentTaskRecoveryIntegrationTest.FixedClockConfiguration::class)
class PaymentTaskRecoveryIntegrationTest @Autowired constructor(
    private val repository: OutboxEventRepository,
    private val auditRepository: PaymentTaskReplayAuditRepository,
    private val service: PaymentTaskService,
    private val entityManager: EntityManager,
    private val transactionManager: PlatformTransactionManager,
    private val clock: Clock,
) {
    @MockitoBean
    private lateinit var adminAccessService: AdminAccessService

    @Test
    fun `order filtered inventory case can be resolved once with the operator audit`() {
        val review = task("PAYMENT_INVENTORY_REVIEW", OutboxEvent.Status.NEEDS_REPLAY, aggregateId = 41)
        task("PAYMENT_INVENTORY_REVIEW", OutboxEvent.Status.NEEDS_REPLAY, aggregateId = 42)
        task("STRIPE_WEBHOOK", OutboxEvent.Status.NEEDS_REPLAY, "PAYMENT", 0)
        val id = requireNotNull(review.id)
        assertEquals(listOf(id), service.list(99, 0, 20, null, 41).content.map { it.id })
        assertFailsWith<top.foxball.shopmall.handler.BusinessException> { service.retry(99, id, "库存已核对") }
        val resolved = service.resolveInventoryReview(99, id, "库存已核对")
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, resolved.status)
        assertEquals(99L, resolved.lastReplayedBy)
        assertEquals(resolved.lastReplayedAt, service.resolveInventoryReview(98, id, "重复结案").lastReplayedAt)
        assertEquals(1L, service.summary(99).inventoryReview)
    }

    @Test
    fun `database scope filters list counts and summaries including reconciliation and webhook aggregate zero`() {
        val orderEventTypes = setOf(
            "PAYMENT_CANCEL_OR_REFUND", "PAYMENT_CONFLICT_REFUND", "PAYMENT_REFUND_REQUESTED",
            "REFUND_CONFIRMED", "REFUND_REQUESTED_NOTICE", "PAYMENT_RECONCILE",
        )
        val failures = orderEventTypes.flatMap { type ->
            listOf(task(type, OutboxEvent.Status.DEAD), task(type, OutboxEvent.Status.NEEDS_REPLAY))
        } + listOf(
            task("STRIPE_WEBHOOK", OutboxEvent.Status.DEAD, "PAYMENT", 0),
            task("STRIPE_WEBHOOK", OutboxEvent.Status.NEEDS_REPLAY, "PAYMENT", 0),
            task("PAYMENT_INVENTORY_REVIEW", OutboxEvent.Status.DEAD),
            task("PAYMENT_INVENTORY_REVIEW", OutboxEvent.Status.NEEDS_REPLAY),
        )
        task("PAYMENT_RECONCILE", OutboxEvent.Status.PENDING)
        task("PAYMENT_RECONCILE", OutboxEvent.Status.SENT)
        task("PAYMENT_RECONCILE", OutboxEvent.Status.ACKNOWLEDGED)
        task("PAID", OutboxEvent.Status.DEAD)
        task("REFUND_CONFIRMED", OutboxEvent.Status.NEEDS_REPLAY, "SHIPMENT")
        task("OTHER", OutboxEvent.Status.DEAD, "PAYMENT")
        entityManager.flush()
        entityManager.clear()

        val first = service.list(99, 0, 5, null)
        val all = service.list(99, 0, 100, null)
        assertEquals(16L, first.totalElements)
        assertEquals(5, first.numberOfElements)
        assertEquals(0, first.number)
        assertEquals(failures.map { it.id }.toSet(), all.content.map { it.id }.toSet())
        assertEquals(8L, service.list(99, 0, 20, OutboxEvent.Status.NEEDS_REPLAY).totalElements)
        assertEquals(PaymentTaskSummary(pending = 1, failed = 16, needsReplay = 8, dead = 8, inventoryReview = 2), service.summary(99))
        assertNotNull(
            repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)
                .single { it.status == OutboxEvent.Status.PENDING }.oldestCreatedAt,
        )

        val ordered = all.content.sortedWith(
            compareByDescending<OutboxEvent> { it.createdAt }.thenByDescending { it.id },
        )
        assertEquals(ordered.map { it.id }, all.content.map { it.id })
        val second = service.list(99, 1, 5, null)
        assertEquals(ordered.drop(5).take(5).map { it.id }, second.content.map { it.id })
    }

    @Test
    fun `retry commits audit and task together and allows another replay after a new failure`() {
        val event = task("PAYMENT_REFUND_REQUESTED", OutboxEvent.Status.DEAD)
        val taskId = requireNotNull(event.id)
        val payload = event.payload

        service.retry(99, taskId, "首次恢复")
        entityManager.flush()
        entityManager.clear()
        val replayed = repository.findById(taskId).orElseThrow()
        assertEquals(OutboxEvent.Status.PENDING, replayed.status)
        assertEquals(0, replayed.attempts)
        assertEquals(clock.instant(), replayed.nextAttemptAt)
        assertEquals(payload, replayed.payload)
        assertEquals(LocalDateTime.now(clock), replayed.lastReplayedAt)
        assertEquals(99L, replayed.lastReplayedBy)
        assertNull(replayed.lastErrorCode)
        assertEquals(1, auditRepository.findAll().count { it.taskId == taskId })

        replayed.status = OutboxEvent.Status.NEEDS_REPLAY
        replayed.attempts = 3
        entityManager.flush()
        entityManager.clear()
        service.retry(100, taskId, "再次恢复")
        entityManager.flush()
        entityManager.clear()
        val audits = auditRepository.findAll().filter { it.taskId == taskId }.sortedBy { it.id }
        assertEquals(listOf(8, 3), audits.map { it.previousAttempts })
        assertEquals(listOf(OutboxEvent.Status.DEAD, OutboxEvent.Status.NEEDS_REPLAY), audits.map { it.previousStatus })
        assertEquals(listOf(99L, 100L), audits.map { it.operatorId })
        assertEquals(listOf("首次恢复", "再次恢复"), audits.map { it.reason })
        assertEquals(payload, repository.findById(taskId).orElseThrow().payload)
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `concurrent administrators create one replay audit and cannot reset subsequent SENT progress`() {
        val event = task("PAYMENT_RECONCILE", OutboxEvent.Status.DEAD)
        val taskId = requireNotNull(event.id)
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            val futures = listOf(99L, 100L).map { adminId ->
                pool.submit(
                    Callable {
                        ready.countDown()
                        check(start.await(5, TimeUnit.SECONDS))
                        service.retry(adminId, taskId, "并发恢复").lastReplayedBy
                    },
                )
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val operators = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, operators.distinct().size)
            val audits = auditRepository.findAll().filter { it.taskId == taskId }
            assertEquals(1, audits.size)
            assertEquals(operators.first(), audits.single().operatorId)
            assertEquals(8, audits.single().previousAttempts)
            assertEquals(OutboxEvent.Status.PENDING, repository.findById(taskId).orElseThrow().status)

            TransactionTemplate(transactionManager).executeWithoutResult {
                val sent = requireNotNull(repository.lockById(taskId))
                sent.status = OutboxEvent.Status.SENT
                sent.attempts = 2
                sent.nextAttemptAt = clock.instant().plusSeconds(15)
            }
            val repeated = service.retry(101, taskId, "请求重发")
            assertEquals(OutboxEvent.Status.SENT, repeated.status)
            assertEquals(2, repeated.attempts)
            assertEquals(clock.instant().plusSeconds(15), repeated.nextAttemptAt)
            assertEquals(operators.first(), repeated.lastReplayedBy)
            assertEquals(1, auditRepository.findAll().count { it.taskId == taskId })
        } finally {
            start.countDown()
            pool.shutdownNow()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            auditRepository.deleteAll(auditRepository.findAll().filter { it.taskId == taskId })
            repository.deleteById(taskId)
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `transaction rollback retains failed task and removes replay audit`() {
        val taskId = requireNotNull(task("PAYMENT_REFUND_REQUESTED", OutboxEvent.Status.DEAD).id)
        try {
            assertFailsWith<IllegalStateException> {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    service.retry(99, taskId, "事务回滚")
                    repository.flush()
                    auditRepository.flush()
                    throw IllegalStateException("abort")
                }
            }

            val event = repository.findById(taskId).orElseThrow()
            assertEquals(OutboxEvent.Status.DEAD, event.status)
            assertEquals(8, event.attempts)
            assertEquals("OUTBOX_RELAY_FAILED", event.lastErrorCode)
            assertNull(event.lastReplayedAt)
            assertNull(event.lastReplayedBy)
            assertEquals(0, auditRepository.findAll().count { it.taskId == taskId })
        } finally {
            auditRepository.deleteAll(auditRepository.findAll().filter { it.taskId == taskId })
            repository.deleteById(taskId)
        }
    }

    @Test
    fun `empty summary and status pages are zero`() {
        assertEquals(PaymentTaskSummary(0, 0, 0, 0), service.summary(99))
        assertEquals(
            0L,
            repository.findPaymentTasks(
                PaymentTaskScope.orderEventTypes,
                PaymentTaskScope.failedStatuses,
                PageRequest.of(0, 20),
            ).totalElements,
        )
    }

    private fun task(
        eventType: String,
        status: OutboxEvent.Status,
        aggregateType: String = "ORDER",
        aggregateId: Long = 42,
    ): OutboxEvent = repository.saveAndFlush(
        OutboxEvent(
            aggregateType = aggregateType,
            aggregateId = aggregateId,
            eventType = eventType,
            status = status,
            attempts = 8,
            payload = """{"refundAttemptKey":"persisted-attempt","orderId":42}""",
            lastErrorCode = "OUTBOX_RELAY_FAILED",
        ),
    )

    @TestConfiguration(proxyBeanMethods = false)
    class FixedClockConfiguration {
        @Bean
        fun clock(): Clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneId.of("Asia/Shanghai"))
    }
}
