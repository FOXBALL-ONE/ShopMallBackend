package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.service.impl.PaymentTaskServiceImpl
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class PaymentTaskServiceImplTest {
    private val repository = mock(OutboxEventRepository::class.java)
    private val auditRepository = mock(PaymentTaskReplayAuditRepository::class.java)
    private val access = mock(AdminAccessService::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneId.of("Asia/Shanghai"))
    private val service = PaymentTaskServiceImpl(repository, auditRepository, access, clock, mock(EntityManager::class.java))

    @ParameterizedTest
    @EnumSource(value = OutboxEvent.Status::class, names = ["DEAD", "NEEDS_REPLAY"])
    fun `retry resets failed delivery and audits the old attempts without replacing payload`(status: OutboxEvent.Status) {
        val event = task(status)

        val result = service.retry(99, 7, "  已核对退款状态  ")

        assertSame(event, result)
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(0, event.attempts)
        assertEquals(clock.instant(), event.nextAttemptAt)
        assertEquals(LocalDateTime.of(2026, 11, 21, 16, 9, 10), event.lastReplayedAt)
        assertEquals(99L, event.lastReplayedBy)
        assertEquals("""{"refundAttemptKey":"same-refund-attempt","orderId":42}""", event.payload)
        assertNull(event.lastErrorCode)
        val audit = ArgumentCaptor.forClass(PaymentTaskReplayAudit::class.java)
        verify(auditRepository).save(audit.capture())
        assertEquals(7L, audit.value.taskId)
        assertEquals(99L, audit.value.operatorId)
        assertEquals("已核对退款状态", audit.value.reason)
        assertEquals(status, audit.value.previousStatus)
        assertEquals(8, audit.value.previousAttempts)
        assertEquals(event.lastReplayedAt, audit.value.replayedAt)
        inOrder(access, repository).apply {
            verify(access).requireAdminForUpdate(99)
            verify(repository).lockById(7)
        }
    }

    @ParameterizedTest
    @EnumSource(value = OutboxEvent.Status::class, names = ["PENDING", "SENT", "ACKNOWLEDGED"])
    fun `duplicate retry preserves current progress and original operator`(status: OutboxEvent.Status) {
        val event = task(status).apply {
            lastReplayedAt = LocalDateTime.now(clock).minusHours(1)
            lastReplayedBy = 98
            acknowledgedAt = if (status == OutboxEvent.Status.ACKNOWLEDGED) clock.instant() else null
        }
        val nextAttemptAt = event.nextAttemptAt
        val replayedAt = event.lastReplayedAt

        assertSame(event, service.retry(99, 7, "重复点击"))

        assertEquals(status, event.status)
        assertEquals(8, event.attempts)
        assertEquals(nextAttemptAt, event.nextAttemptAt)
        assertEquals(replayedAt, event.lastReplayedAt)
        assertEquals(98L, event.lastReplayedBy)
        assertEquals("PAYMENT_PROVIDER_UNAVAILABLE", event.lastErrorCode)
        verifyNoInteractions(auditRepository)
    }

    @ParameterizedTest
    @EnumSource(value = OutboxEvent.Status::class, names = ["PENDING", "SENT", "ACKNOWLEDGED"])
    fun `active or completed tasks without a replay are rejected without a reset`(status: OutboxEvent.Status) {
        val event = task(status)

        val error = assertFailsWith<BusinessException> { service.retry(99, 7, "重试") }

        assertEquals(HttpStatus.CONFLICT, error.status)
        assertEquals(status, event.status)
        assertEquals(8, event.attempts)
        verifyNoInteractions(auditRepository)
    }

    @ParameterizedTest
    @EnumSource(MailReviewOutcome::class)
    fun `ordinary mail retry cannot create an audit using a reserved review marker`(outcome: MailReviewOutcome) {
        val event = task(OutboxEvent.Status.DEAD).apply { eventType = "PAID" }

        val error = assertFailsWith<IllegalArgumentException> {
            service.retry(99, 7, "  ${outcome.auditMarker} 已检查发件服务")
        }

        kotlin.test.assertContains(requireNotNull(error.message), outcome.auditMarker)
        assertEquals(OutboxEvent.Status.DEAD, event.status)
        assertEquals(8, event.attempts)
        assertNull(event.lastReplayedAt)
        verifyNoInteractions(auditRepository)
    }

    @Test
    fun `unrelated tasks and missing tasks cannot be replayed`() {
        listOf("ORDER" to "SHIPPED", "SHIPMENT" to "REFUND_CONFIRMED", "PAYMENT" to "OTHER").forEach { (type, eventType) ->
            task(OutboxEvent.Status.DEAD).apply {
                aggregateType = type
                this.eventType = eventType
            }
            assertFailsWith<ResourceNotFoundException> { service.retry(99, 7, "重试") }
        }
        `when`(repository.lockById(7)).thenReturn(null)
        assertFailsWith<ResourceNotFoundException> { service.retry(99, 7, "重试") }
        verifyNoInteractions(auditRepository)
    }

    @Test
    fun `webhook aggregate zero is eligible`() {
        task(OutboxEvent.Status.DEAD).apply {
            aggregateType = "PAYMENT"
            aggregateId = 0
            eventType = "STRIPE_WEBHOOK"
        }

        assertEquals(OutboxEvent.Status.PENDING, service.retry(99, 7, "重试 webhook").status)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "\n\t"])
    fun `blank reasons do not touch a task`(reason: String) {
        assertFailsWith<IllegalArgumentException> { service.retry(99, 7, reason) }
        verifyNoInteractions(repository, auditRepository)
    }

    @Test
    fun `invalid reason length task id and pagination fail before accessing tasks`() {
        assertFailsWith<IllegalArgumentException> { service.retry(99, 7, "x".repeat(201)) }
        assertFailsWith<IllegalArgumentException> { service.retry(99, 0, "重试") }
        assertFailsWith<IllegalArgumentException> { service.list(99, -1, 20, null) }
        assertFailsWith<IllegalArgumentException> { service.list(99, 0, 0, null) }
        assertFailsWith<IllegalArgumentException> { service.list(99, 0, 101, null) }
        verifyNoInteractions(repository, auditRepository)
    }

    @Test
    fun `listing preserves the explicit delivery status`() {
        val pageable = PageRequest.of(0, 20)
        `when`(repository.findPaymentTasks(PaymentTaskScope.orderEventTypes, setOf(OutboxEvent.Status.SENT), pageable))
            .thenReturn(Page.empty(pageable))

        service.list(99, 0, 20, OutboxEvent.Status.SENT)

        verify(repository).findPaymentTasks(PaymentTaskScope.orderEventTypes, setOf(OutboxEvent.Status.SENT), pageable)
    }

    @Test
    fun `every operation requires an active administrator before accessing tasks`() {
        doThrow(ForbiddenException()).`when`(access).requireAdmin(99)
        doThrow(ForbiddenException()).`when`(access).requireAdminForUpdate(99)

        assertFailsWith<ForbiddenException> { service.list(99, 0, 20, null) }
        assertFailsWith<ForbiddenException> { service.summary(99) }
        assertFailsWith<ForbiddenException> { service.mailReviewHistory(99, 7, 0, 20) }
        assertFailsWith<ForbiddenException> { service.retry(99, 7, "重试") }
        assertFailsWith<ForbiddenException> { service.resolveInventoryReview(99, 7, "结案") }
        assertFailsWith<ForbiddenException> {
            service.reviewMail(99, 7, MailReviewOutcome.DELIVERY_CONFIRMED, "a".repeat(64), true, "已核实")
        }

        verifyNoInteractions(repository, auditRepository)
    }

    private fun task(status: OutboxEvent.Status): OutboxEvent = OutboxEvent(
        id = 7,
        aggregateType = "ORDER",
        aggregateId = 42,
        eventType = "PAYMENT_REFUND_REQUESTED",
        payload = """{"refundAttemptKey":"same-refund-attempt","orderId":42}""",
        status = status,
        attempts = 8,
        nextAttemptAt = clock.instant().plusSeconds(300),
        lastErrorCode = "PAYMENT_PROVIDER_UNAVAILABLE",
    ).also { `when`(repository.lockById(7)).thenReturn(it) }
}
