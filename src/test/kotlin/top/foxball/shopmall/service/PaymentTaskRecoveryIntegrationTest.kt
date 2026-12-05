package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.controller.admin.AdminPaymentTaskController
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.PaymentTaskServiceImpl
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
    fun `legacy inventory acknowledgements are counted and filtered as awaiting manual action until closed`() {
        val legacy = task(PaymentInventoryReview.EVENT_TYPE, OutboxEvent.Status.ACKNOWLEDGED).apply {
            acknowledgedAt = clock.instant().minusSeconds(3600)
            lastReplayedAt = LocalDateTime.now(clock).minusHours(1)
        }
        val completed = task(PaymentInventoryReview.EVENT_TYPE, OutboxEvent.Status.ACKNOWLEDGED).apply {
            lastReplayedAt = LocalDateTime.now(clock)
            lastReplayedBy = 98
        }
        val unrelated = task("PAID", OutboxEvent.Status.ACKNOWLEDGED)
        val dead = task(PaymentInventoryReview.EVENT_TYPE, OutboxEvent.Status.DEAD)
        task(PaymentInventoryReview.EVENT_TYPE, OutboxEvent.Status.ACKNOWLEDGED, aggregateId = 43)
        entityManager.flush()
        entityManager.clear()

        val first = service.list(99, 0, 1, null, 42)
        assertEquals(2L, first.totalElements)
        assertEquals(dead.id, first.content.single().id)
        assertEquals(legacy.id, service.list(99, 1, 1, null, 42).content.single().id)
        assertEquals(legacy.id, service.list(99, 0, 20, OutboxEvent.Status.NEEDS_REPLAY, 42).content.single().id)
        assertEquals(dead.id, service.list(99, 0, 20, OutboxEvent.Status.DEAD, 42).content.single().id)
        assertEquals(setOf(completed.id, unrelated.id), service.list(99, 0, 20, OutboxEvent.Status.ACKNOWLEDGED, 42).content.map { it.id }.toSet())
        assertEquals(PaymentTaskSummary(0, 3, 2, 1, 3), service.summary(99))

        service.resolveInventoryReview(99, requireNotNull(legacy.id), "已核对并结案")
        entityManager.flush()
        entityManager.clear()

        assertEquals(dead.id, service.list(99, 0, 20, null, 42).content.single().id)
        assertEquals(setOf(legacy.id, completed.id, unrelated.id), service.list(99, 0, 20, OutboxEvent.Status.ACKNOWLEDGED, 42).content.map { it.id }.toSet())
        assertEquals(PaymentTaskSummary(0, 2, 1, 1, 2), service.summary(99))
    }

    @Test
    fun `refund confirmations require their original snapshot before the task can be requeued`() {
        val dead = task("REFUND_CONFIRMED", OutboxEvent.Status.DEAD).apply { payload = """{"orderId":42}""" }
        val needsReplay = task("REFUND_CONFIRMED", OutboxEvent.Status.NEEDS_REPLAY).apply { payload = """{"orderId":42}""" }
        val valid = task("REFUND_CONFIRMED", OutboxEvent.Status.DEAD).apply {
            payload = """{"orderId":42,"refund":{"providerRefundId":"re_example","providerPaymentId":"pi_example","amount":{"value":"12.50","currency":"USD"},"status":"SUCCEEDED"}}"""
        }
        val validId = requireNotNull(valid.id)
        val originalPayload = valid.payload
        entityManager.flush()
        entityManager.clear()

        assertEquals(OutboxEvent.Status.PENDING, service.retry(99, validId, "重排原退款快照").status)
        listOf(dead, needsReplay).forEach { legacy ->
            val legacyId = requireNotNull(legacy.id)
            val error = assertFailsWith<BusinessException> { service.retry(99, legacyId, "已核对旧退款") }
            assertEquals(HttpStatus.CONFLICT, error.status)
            assertTrue(error.message.contains("退款快照"))
            val retained = repository.findById(legacyId).orElseThrow()
            assertEquals(legacy.status, retained.status)
            assertEquals(8, retained.attempts)
            assertEquals(legacy.payload, retained.payload)
        }
        entityManager.flush()
        entityManager.clear()
        assertEquals(originalPayload, repository.findById(validId).orElseThrow().payload)
        assertEquals(listOf(validId), auditRepository.findAll().map { it.taskId })
    }

    @Test
    fun `historical and uncertain notices require an explicit verified judgment and persist it in the audit`() {
        val historical = task("REFUND_REQUESTED_NOTICE", OutboxEvent.Status.NEEDS_REPLAY).apply {
            lastErrorCode = PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE
            payload = """{"orderId":42,"refund":{"providerRefundId":"re_historical","providerPaymentId":"pi_example","amount":{"value":"12.50","currency":"USD"},"status":"PENDING"}}"""
        }
        val legacy = task("REFUND_CONFIRMED", OutboxEvent.Status.DEAD).apply { payload = """{"orderId":42}""" }
        val paid = task("PAID", OutboxEvent.Status.NEEDS_REPLAY).apply { lastErrorCode = "OUTBOX_MAYBE:44-0" }
        val shipment = task("SHIPMENT_DISPATCHED", OutboxEvent.Status.NEEDS_REPLAY, "SHIPMENT").apply {
            lastErrorCode = "OUTBOX_MAYBE:45-0"
        }
        task("SHIPMENT_DISPATCHED", OutboxEvent.Status.DEAD, "SHIPMENT")
        entityManager.flush()
        assertEquals(setOf(historical.id, legacy.id, paid.id, shipment.id), service.list(99, 0, 20, null).content.map { it.id }.toSet())
        assertEquals(4L, service.summary(99).failed)

        listOf(historical, legacy, paid, shipment).forEach { event ->
            assertFailsWith<BusinessException> { service.retry(99, requireNotNull(event.id), "重试") }
        }
        val historicalId = requireNotNull(historical.id)
        val historicalVersion = OutboxMailReview.version(historical)
        val requeue = MailReviewOutcome.REQUEUE_CONFIRMED_NOT_SENT
        assertFailsWith<IllegalArgumentException> {
            service.reviewMail(99, historicalId, requeue, historicalVersion, false, "未核实")
        }
        assertFailsWith<BusinessException> {
            service.reviewMail(99, requireNotNull(legacy.id), requeue, OutboxMailReview.version(legacy), true, "缺少快照")
        }
        assertEquals(
            OutboxEvent.Status.PENDING,
            service.reviewMail(99, historicalId, requeue, historicalVersion, true, "邮件记录未接收，退款事实已核实").status,
        )
        historical.status = OutboxEvent.Status.NEEDS_REPLAY
        historical.lastErrorCode = "OUTBOX_MAYBE:50-0"
        assertFailsWith<BusinessException> {
            service.reviewMail(99, historicalId, requeue, historicalVersion, true, "旧核查结果")
        }

        listOf(legacy, paid, shipment).forEach { event ->
            val id = requireNotNull(event.id)
            val version = OutboxMailReview.version(event)
            val close = MailReviewOutcome.CLOSED_WITHOUT_SENDING
            assertEquals(
                OutboxEvent.Status.ACKNOWLEDGED,
                service.reviewMail(99, id, close, version, true, "外部记录已核对，登记结案").status,
            )
            assertFailsWith<BusinessException> {
                service.reviewMail(98, id, close, version, true, "已结案的旧请求")
            }
        }
        repository.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, clock.instant().plusSeconds(1))
        entityManager.flush()
        entityManager.clear()
        assertEquals(
            setOf(legacy.id, paid.id, shipment.id),
            service.list(99, 0, 20, OutboxEvent.Status.ACKNOWLEDGED).content.map { it.id }.toSet(),
        )
        val audits = auditRepository.findAll().associateBy { it.taskId }
        assertEquals(4, audits.size)
        assertTrue(requireNotNull(audits[historicalId]).reason.startsWith("[REQUEUE_CONFIRMED_NOT_SENT] "))
        val shipmentAudit = requireNotNull(audits[requireNotNull(shipment.id)])
        assertEquals(99L, shipmentAudit.operatorId)
        assertEquals("[CLOSED_WITHOUT_SENDING] 外部记录已核对，登记结案", shipmentAudit.reason)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, shipmentAudit.previousStatus)
    }

    @Test
    fun `shipment review ids include all failed uncertain notifications and exact links survive review`() {
        val first = task("SHIPMENT_DISPATCHED", OutboxEvent.Status.NEEDS_REPLAY, "SHIPMENT", 71).apply {
            lastErrorCode = "OUTBOX_MAYBE:90-0"
        }
        val second = task("SHIPMENT_DISPATCHED", OutboxEvent.Status.DEAD, "SHIPMENT", 71).apply {
            lastErrorCode = OutboxMailReview.LEGACY_SEND_ERROR
        }
        task("SHIPMENT_DISPATCHED", OutboxEvent.Status.PENDING, "SHIPMENT", 71)
        task("SHIPMENT_DISPATCHED", OutboxEvent.Status.NEEDS_REPLAY, "SHIPMENT", 72).apply {
            lastErrorCode = OutboxMailReview.UNCERTAIN_ERROR
        }
        task("SHIPMENT_LABEL_REQUESTED", OutboxEvent.Status.DEAD, "SHIPMENT", 71).apply {
            lastErrorCode = OutboxMailReview.UNCERTAIN_ERROR
        }
        entityManager.flush()

        val firstId = requireNotNull(first.id)
        val secondId = requireNotNull(second.id)
        assertEquals(listOf(secondId, firstId), repository.findShipmentMailReviewTaskIds(71, PaymentTaskScope.failedStatuses))
        assertEquals(firstId, service.list(99, 0, 20, null, taskId = firstId).content.single().id)
        assertEquals(0L, service.list(99, 0, 20, OutboxEvent.Status.DEAD, taskId = firstId).totalElements)
        service.reviewMail(99, firstId, MailReviewOutcome.DELIVERY_CONFIRMED, OutboxMailReview.version(first), true, "发件记录已核实")

        assertEquals(listOf(secondId), repository.findShipmentMailReviewTaskIds(71, PaymentTaskScope.failedStatuses))
        val linked = service.list(99, 0, 20, null, taskId = firstId).content.single()
        assertEquals(firstId, linked.id)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, linked.status)
        assertEquals(firstId, service.list(99, 0, 20, OutboxEvent.Status.ACKNOWLEDGED, taskId = firstId).content.single().id)
    }

    @Test
    fun `mail audit history is scoped to one eligible task and paged newest first with stable ties`() {
        val taskId = requireNotNull(task("PAID", OutboxEvent.Status.ACKNOWLEDGED).id)
        val otherId = requireNotNull(task("REFUND_CONFIRMED", OutboxEvent.Status.ACKNOWLEDGED).id)
        val nonMailId = requireNotNull(task("PAYMENT_RECONCILE", OutboxEvent.Status.DEAD).id)
        val at = LocalDateTime.now(clock)
        val old = auditRepository.save(PaymentTaskReplayAudit(taskId = taskId, operatorId = 99, reason = "旧重试依据", replayedAt = at))
        auditRepository.save(PaymentTaskReplayAudit(taskId = otherId, operatorId = 99, reason = "其他任务", replayedAt = at))
        val latest = auditRepository.save(
            PaymentTaskReplayAudit(taskId = taskId, operatorId = 99, reason = "[DELIVERY_CONFIRMED] 发件记录", replayedAt = at),
        )

        val first = service.mailReviewHistory(99, taskId, 0, 1)
        assertEquals(2L, first.totalElements)
        assertEquals(latest.id, first.content.single().id)
        assertEquals(old.id, service.mailReviewHistory(99, taskId, 1, 1).content.single().id)
        assertFailsWith<ResourceNotFoundException> { service.mailReviewHistory(99, nonMailId, 0, 20) }
    }

    @Test
    fun `database scope filters list counts and summaries including reconciliation and webhook aggregate zero`() {
        val orderEventTypes = setOf(
            "PAID", "PAYMENT_CANCEL_OR_REFUND", "PAYMENT_CONFLICT_REFUND", "PAYMENT_REFUND_REQUESTED",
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
        task("SHIPMENT_DISPATCHED", OutboxEvent.Status.DEAD, "SHIPMENT")
        task("REFUND_CONFIRMED", OutboxEvent.Status.NEEDS_REPLAY, "SHIPMENT")
        task("OTHER", OutboxEvent.Status.DEAD, "PAYMENT")
        entityManager.flush()
        entityManager.clear()

        val first = service.list(99, 0, 5, null)
        val all = service.list(99, 0, 100, null)
        assertEquals(18L, first.totalElements)
        assertEquals(5, first.numberOfElements)
        assertEquals(0, first.number)
        assertEquals(failures.map { it.id }.toSet(), all.content.map { it.id }.toSet())
        assertEquals(9L, service.list(99, 0, 20, OutboxEvent.Status.NEEDS_REPLAY).totalElements)
        assertEquals(PaymentTaskSummary(pending = 1, failed = 18, needsReplay = 9, dead = 9, inventoryReview = 2), service.summary(99))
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
        val event = task("PAID", OutboxEvent.Status.DEAD)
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

@DataJpaTest
@ActiveProfiles("test")
@Import(
    PaymentTaskServiceImpl::class,
    PaymentTaskRecoveryIntegrationTest.FixedClockConfiguration::class,
    PaymentTaskAuthorizationIntegrationTest.AuthorizationConfiguration::class,
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentTaskAuthorizationIntegrationTest @Autowired constructor(
    private val repository: OutboxEventRepository,
    private val audits: PaymentTaskReplayAuditRepository,
    private val users: UserRepository,
    private val service: PaymentTaskService,
    private val transactionManager: PlatformTransactionManager,
) {
    @Test
    fun `ordinary mail retry persists its plain reason and admin can read it through the history endpoint`() {
        val fixtureName = "mail-retry-${UUID.randomUUID()}"
        val adminId = requireNotNull(users.saveAndFlush(
            User(username = fixtureName, email = "$fixtureName@example.invalid", password = "fixture", role = Role.ADMIN),
        ).id)
        val taskId = requireNotNull(repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = 99, eventType = "PAID",
                status = OutboxEvent.Status.NEEDS_REPLAY, attempts = 5, lastErrorCode = OutboxMailReview.PREPARATION_ERROR,
            ),
        ).id)
        val mvc = MockMvcBuilders.standaloneSetup(
            AdminPaymentTaskController(service, ResponseBuilder(), Clock.systemUTC(), mock(AlipayOrderPaymentService::class.java)),
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        val taskPath = "/admin/api/payment-tasks/$taskId"
        try {
            SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(adminId, null)
            mvc.perform(post("$taskPath/retry").param("reason", "  [DELIVERY_CONFIRMED] 已检查模板"))
                .andExpect(status().isBadRequest)
            assertEquals(OutboxEvent.Status.NEEDS_REPLAY, repository.findById(taskId).orElseThrow().status)
            assertEquals(0L, audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 1)).totalElements)

            val plainReason = "[工单 S-42] 邮件模板已修复"
            mvc.perform(post("$taskPath/retry").param("reason", "  $plainReason  "))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.status").value("PENDING"))
            mvc.perform(get("/admin/api/payment-tasks").param("task_id", taskId.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.data.items[0].last_replayed_by").value(adminId.toInt()))
            mvc.perform(get("$taskPath/mail-review-history").param("size", "1"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].reason").value(plainReason))
                .andExpect(jsonPath("$.data.items[0].outcome").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].previous_status").value("NEEDS_REPLAY"))
                .andExpect(jsonPath("$.data.items[0].previous_attempts").value(5))
        } finally {
            SecurityContextHolder.clearContext()
            audits.deleteAll(audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 100)).content)
            repository.deleteById(taskId)
            users.deleteById(adminId)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["review", "retry", "resolve"])
    fun `committed account revocation rejects waiting writes without changing task or audit`(action: String) {
        val fixtureName = "payment-task-${UUID.randomUUID()}"
        val adminId = requireNotNull(users.saveAndFlush(
            User(username = fixtureName, email = "$fixtureName@example.invalid", password = "fixture", role = Role.ADMIN),
        ).id)
        val eventType = when (action) {
            "review" -> "PAID"
            "resolve" -> PaymentInventoryReview.EVENT_TYPE
            else -> "PAYMENT_RECONCILE"
        }
        val task = repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = 99, eventType = eventType,
                status = OutboxEvent.Status.NEEDS_REPLAY, attempts = 5,
                lastErrorCode = if (action == "review") OutboxMailReview.UNCERTAIN_ERROR else "REVIEW_REQUIRED",
            ),
        )
        val taskId = requireNotNull(task.id)
        val waiting = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = TransactionTemplate(transactionManager).execute {
                requireNotNull(users.findByIdForUpdate(adminId)).enabled = false
                val future = executor.submit<Throwable?> {
                    waiting.countDown()
                    runCatching {
                        when (action) {
                            "review" -> service.reviewMail(
                                adminId, taskId, MailReviewOutcome.DELIVERY_CONFIRMED,
                                OutboxMailReview.version(task), true, "邮件记录已核对",
                            )
                            "resolve" -> service.resolveInventoryReview(adminId, taskId, "库存已核对")
                            else -> service.retry(adminId, taskId, "渠道已核对")
                        }
                    }.exceptionOrNull()
                }
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                assertFailsWith<TimeoutException> { future.get(200, TimeUnit.MILLISECONDS) }
                future
            }
            assertTrue(requireNotNull(pending).get(5, TimeUnit.SECONDS) is ForbiddenException)

            val retained = repository.findById(taskId).orElseThrow()
            assertEquals(task.status, retained.status)
            assertEquals(task.attempts, retained.attempts)
            assertEquals(task.lastErrorCode, retained.lastErrorCode)
            assertNull(retained.lastReplayedBy)
            assertNull(retained.lastReplayedAt)
            assertNull(retained.acknowledgedAt)
            assertEquals(0L, audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 1)).totalElements)
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            audits.deleteAll(audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 100)).content)
            repository.deleteById(taskId)
            users.deleteById(adminId)
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class AuthorizationConfiguration {
        @Bean
        fun adminAccessService(users: UserRepository): AdminAccessService = AdminAccessService(users)
    }
}
