package top.foxball.shopmall.controller

import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminPaymentTaskController
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.MailReviewOutcome
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.service.PaymentTaskSummary
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class AdminPaymentTaskControllerTest {
    private val service = mock(PaymentTaskService::class.java)
    private val alipay = mock(AlipayOrderPaymentService::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneId.of("Asia/Shanghai"))
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setup() {
        mvc = MockMvcBuilders.standaloneSetup(AdminPaymentTaskController(service, ResponseBuilder(), clock, alipay))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    @AfterEach
    fun cleanup() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `Alipay refusal exposes the original channel reason and records a separate disposition`() {
        val event = OutboxEvent(
            id = 17, aggregateType = "ORDER", aggregateId = 33,
            eventType = PaymentTaskScope.ALIPAY_REFUND_REJECTED, status = OutboxEvent.Status.NEEDS_REPLAY,
            lastErrorCode = "ALIPAY_REFUND_NOT_ALLOWED",
            payload = """{"refundAttemptKey":"attempt-33","channelCode":"ACQ.TRADE_NOT_ALLOW_REFUND","errorCode":"ALIPAY_REFUND_NOT_ALLOWED"}""",
        )
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(listOf(event)))
        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].alipay_refund_rejection.refund_attempt_key").value("attempt-33"))
            .andExpect(jsonPath("$.data.items[0].alipay_refund_rejection.channel_code").value("ACQ.TRADE_NOT_ALLOW_REFUND"))
            .andExpect(jsonPath("$.data.items[0].alipay_refund_rejection.can_restore_fulfillment").value(true))

        val reviewedAt = LocalDateTime.now(clock)
        `when`(alipay.restoreFulfillmentAfterRefundRejection(99, 17, "已核对原实收")).thenReturn(
            OutboxEvent(id = 17, status = OutboxEvent.Status.ACKNOWLEDGED, lastReplayedAt = reviewedAt, lastReplayedBy = 99),
        )
        mvc.perform(post("/admin/api/payment-tasks/17/restore-alipay-fulfillment").param("reason", "已核对原实收"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("ACKNOWLEDGED"))
            .andExpect(jsonPath("$.data.resolved_by").value(99))
            .andExpect(jsonPath("$.data.resolved_at").value("2026-11-21T16:09:10"))
    }

    @Test
    fun `list uses zero based defaults and exposes only task metadata with local ISO dates`() {
        val event = OutboxEvent(
            id = 7,
            aggregateType = "PAYMENT",
            aggregateId = 0,
            eventType = "STRIPE_WEBHOOK",
            payload = """{"secret":"must-not-be-in-response"}""",
            status = OutboxEvent.Status.DEAD,
            attempts = 8,
            createdAt = clock.instant(),
            nextAttemptAt = clock.instant().plusSeconds(30),
            lastErrorCode = "OUTBOX_RELAY_FAILED",
            lastReplayedAt = LocalDateTime.now(clock).minusHours(1),
            lastReplayedBy = 98,
        )
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(listOf(event), PageRequest.of(0, 20), 23))

        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].id").value(7))
            .andExpect(jsonPath("$.data.items[0].aggregate_type").value("PAYMENT"))
            .andExpect(jsonPath("$.data.items[0].aggregate_id").value(0))
            .andExpect(jsonPath("$.data.items[0].event_type").value("STRIPE_WEBHOOK"))
            .andExpect(jsonPath("$.data.items[0].status").value("DEAD"))
            .andExpect(jsonPath("$.data.items[0].attempts").value(8))
            .andExpect(jsonPath("$.data.items[0].created_at").value("2026-11-21T16:09:10"))
            .andExpect(jsonPath("$.data.items[0].next_attempt_at").value("2026-11-21T16:09:40"))
            .andExpect(jsonPath("$.data.items[0].last_error_code").value("OUTBOX_RELAY_FAILED"))
            .andExpect(jsonPath("$.data.items[0].last_replayed_at").value("2026-11-21T15:09:10"))
            .andExpect(jsonPath("$.data.items[0].last_replayed_by").value(98))
            .andExpect(jsonPath("$.data.items[0].payload").doesNotExist())
            .andExpect(jsonPath("$.data.total").value(23))
            .andExpect(jsonPath("$.data.page").value(0))
            .andExpect(jsonPath("$.data.size").value(20))
    }

    @Test
    fun `list forwards explicit status and page without subtracting one`() {
        `when`(service.list(99, 1, 5, OutboxEvent.Status.NEEDS_REPLAY, 42, 17))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(1, 5), 5))

        mvc.perform(
            get("/admin/api/payment-tasks").param("page", "1").param("size", "5")
                .param("status", "NEEDS_REPLAY").param("order_id", "42").param("task_id", "17"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.page").value(1))

        verify(service).list(99, 1, 5, OutboxEvent.Status.NEEDS_REPLAY, 42, 17)
    }

    @Test
    fun `mail history returns parsed outcomes and retains legacy reasons verbatim`() {
        val knownOutcome = PaymentTaskReplayAudit(
            id = 12, taskId = 7, operatorId = 99,
            reason = "[MANUALLY_NOTIFIED] 工单 S-42 已人工通知",
            previousStatus = OutboxEvent.Status.NEEDS_REPLAY, previousAttempts = 8,
            replayedAt = LocalDateTime.now(clock),
        )
        val legacy = PaymentTaskReplayAudit(
            id = 11, taskId = 7, operatorId = 98,
            reason = "[旧记录] 查阅发送记录",
            replayedAt = LocalDateTime.now(clock).minusHours(1),
        )
        `when`(service.mailReviewHistory(99, 7, 1, 2))
            .thenReturn(PageImpl(listOf(knownOutcome, legacy), PageRequest.of(1, 2), 4))

        mvc.perform(get("/admin/api/payment-tasks/7/mail-review-history").param("page", "1").param("size", "2"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.total").value(4))
            .andExpect(jsonPath("$.data.page").value(1))
            .andExpect(jsonPath("$.data.size").value(2))
            .andExpect(jsonPath("$.data.items[0].outcome").value("MANUALLY_NOTIFIED"))
            .andExpect(jsonPath("$.data.items[0].reason").value("工单 S-42 已人工通知"))
            .andExpect(jsonPath("$.data.items[0].operator_id").value(99))
            .andExpect(jsonPath("$.data.items[0].acted_at").value("2026-11-21T16:09:10"))
            .andExpect(jsonPath("$.data.items[0].previous_status").value("NEEDS_REPLAY"))
            .andExpect(jsonPath("$.data.items[0].previous_attempts").value(8))
            .andExpect(jsonPath("$.data.items[1].outcome").doesNotExist())
            .andExpect(jsonPath("$.data.items[1].reason").value("[旧记录] 查阅发送记录"))
    }

    @Test
    fun `mail history honors denial of administrator access`() {
        `when`(service.mailReviewHistory(99, 7, 0, 20)).thenThrow(ForbiddenException())

        mvc.perform(get("/admin/api/payment-tasks/7/mail-review-history")).andExpect(status().isForbidden)
    }

    @Test
    fun `list presents the safe error code without exposing delivery tokens`() {
        val events = listOf(
            OutboxEvent(id = 7, status = OutboxEvent.Status.SENT, lastErrorCode = "OUTBOX_LEASE:42-1"),
            OutboxEvent(id = 8, lastErrorCode = "OUTBOX_RETRY:42-0:MailUnavailable"),
        )
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(events))

        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].last_error_code").doesNotExist())
            .andExpect(jsonPath("$.data.items[1].last_error_code").value("MailUnavailable"))
    }

    @Test
    fun `uncertain mail exposes correlation and accepts an audited review form`() {
        val task = OutboxEvent(
            id = 7, aggregateType = "SHIPMENT", aggregateId = 42, eventType = "SHIPMENT_DISPATCHED",
            status = OutboxEvent.Status.NEEDS_REPLAY, lastErrorCode = "OUTBOX_MAYBE:42-1",
        )
        val version = OutboxMailReview.version(task)
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(listOf(task)))
        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].last_error_code").value(OutboxMailReview.UNCERTAIN_ERROR))
            .andExpect(jsonPath("$.data.items[0].mail_review.attempt_id").value("7/42-1"))
            .andExpect(jsonPath("$.data.items[0].mail_review.can_requeue").value(false))
            .andExpect(jsonPath("$.data.items[0].mail_review.version").value(version))

        val outcome = MailReviewOutcome.DELIVERY_CONFIRMED
        val reason = "已核对发件记录"
        `when`(service.reviewMail(99, 7, outcome, version, true, reason)).thenReturn(
            OutboxEvent(
                id = 7, status = OutboxEvent.Status.ACKNOWLEDGED, lastReplayedBy = 99,
                lastReplayedAt = LocalDateTime.now(clock),
            ),
        )
        mvc.perform(
            multipart("/admin/api/payment-tasks/7/review-mail")
                .param("outcome", outcome.name)
                .param("review_version", version)
                .param("verified", "true")
                .param("reason", reason),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("ACKNOWLEDGED"))
            .andExpect(jsonPath("$.data.reviewed_by").value(99))
        verify(service).reviewMail(99, 7, outcome, version, true, reason)
    }

    @Test
    fun `legacy inventory confirmation reports pending manual review and can be submitted as a form`() {
        val legacy = OutboxEvent(
            id = 7,
            aggregateType = "ORDER",
            aggregateId = 42,
            eventType = PaymentInventoryReview.EVENT_TYPE,
            status = OutboxEvent.Status.ACKNOWLEDGED,
            acknowledgedAt = clock.instant().minusSeconds(3600),
        )
        val completed = OutboxEvent(
            id = 8,
            aggregateType = "ORDER",
            aggregateId = 42,
            eventType = PaymentInventoryReview.EVENT_TYPE,
            status = OutboxEvent.Status.ACKNOWLEDGED,
            lastReplayedAt = LocalDateTime.now(clock),
            lastReplayedBy = 98,
        )
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(listOf(legacy, completed)))
        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].status").value("NEEDS_REPLAY"))
            .andExpect(jsonPath("$.data.items[0].can_resolve_inventory_review").value(true))
            .andExpect(jsonPath("$.data.items[0].resolved_at").doesNotExist())
            .andExpect(jsonPath("$.data.items[0].resolved_by").doesNotExist())
            .andExpect(jsonPath("$.data.items[1].status").value("ACKNOWLEDGED"))
            .andExpect(jsonPath("$.data.items[1].can_resolve_inventory_review").value(false))
            .andExpect(jsonPath("$.data.items[1].resolved_by").value(98))

        legacy.lastReplayedAt = LocalDateTime.now(clock)
        legacy.lastReplayedBy = 99
        `when`(service.resolveInventoryReview(99, 7, "已核查并调整库存")).thenReturn(legacy)
        mvc.perform(multipart("/admin/api/payment-tasks/7/resolve").param("reason", "已核查并调整库存"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("ACKNOWLEDGED"))
            .andExpect(jsonPath("$.data.resolved_at").value("2026-11-21T16:09:10"))
            .andExpect(jsonPath("$.data.resolved_by").value(99))
    }

    @Test
    fun `legacy refund notices expose a safe snapshot error and manual verification guidance`() {
        val legacy = OutboxEvent(
            id = 7,
            aggregateType = "ORDER",
            aggregateId = 42,
            eventType = "REFUND_CONFIRMED",
            payload = """{"orderId":42}""",
            status = OutboxEvent.Status.DEAD,
            lastErrorCode = "OUTBOX_RELAY_FAILED",
        )
        `when`(service.list(99, 0, 20, null)).thenReturn(PageImpl(listOf(legacy)))

        mvc.perform(get("/admin/api/payment-tasks"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].last_error_code").value("REFUND_NOTICE_SNAPSHOT_UNRECOVERABLE"))
            .andExpect(jsonPath("$.data.items[0].replay_block_reason").value(containsString("邮件投递记录")))
            .andExpect(jsonPath("$.data.items[0].payload").doesNotExist())
    }

    @Test
    fun `summary has the agreed flat counters`() {
        `when`(service.summary(99)).thenReturn(PaymentTaskSummary(4, 5, 3, 2, 1))

        mvc.perform(get("/admin/api/payment-tasks/summary"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.pending").value(4))
            .andExpect(jsonPath("$.data.failed").value(5))
            .andExpect(jsonPath("$.data.needs_replay").value(3))
            .andExpect(jsonPath("$.data.dead").value(2))
            .andExpect(jsonPath("$.data.inventory_review").value(1))
    }

    @Test
    fun `retry binds reason and exposes the persisted operator and replay time`() {
        `when`(service.retry(99, 7, "已核对"))
            .thenReturn(
                OutboxEvent(
                    id = 7,
                    status = OutboxEvent.Status.PENDING,
                    lastReplayedAt = LocalDateTime.now(clock),
                    lastReplayedBy = 99,
                ),
            )

        mvc.perform(post("/admin/api/payment-tasks/7/retry").param("reason", "已核对"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(7))
            .andExpect(jsonPath("$.data.status").value("PENDING"))
            .andExpect(jsonPath("$.data.attempts").value(0))
            .andExpect(jsonPath("$.data.replayed_at").value("2026-11-21T16:09:10"))
            .andExpect(jsonPath("$.data.replayed_by").value(99))

        verify(service).retry(99, 7, "已核对")
    }

    @Test
    fun `invalid reasons ids pagination and unknown status return bad request before calling service`() {
        mvc.perform(post("/admin/api/payment-tasks/7/retry")).andExpect(status().isBadRequest)
        listOf("", " ", "x".repeat(201)).forEach {
            mvc.perform(post("/admin/api/payment-tasks/7/retry").param("reason", it))
                .andExpect(status().isBadRequest)
        }
        mvc.perform(post("/admin/api/payment-tasks/0/retry").param("reason", "重试")).andExpect(status().isBadRequest)
        listOf("page" to "-1", "size" to "0", "size" to "101", "status" to "UNKNOWN", "order_id" to "0", "task_id" to "0").forEach { (name, value) ->
            mvc.perform(get("/admin/api/payment-tasks").param(name, value)).andExpect(status().isBadRequest)
        }
        mvc.perform(get("/admin/api/payment-tasks/0/mail-review-history")).andExpect(status().isBadRequest)
        mvc.perform(get("/admin/api/payment-tasks/7/mail-review-history").param("size", "101"))
            .andExpect(status().isBadRequest)
        verifyNoInteractions(service)
    }
}
