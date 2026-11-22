package top.foxball.shopmall.controller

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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminPaymentTaskController
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.service.PaymentTaskSummary
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class AdminPaymentTaskControllerTest {
    private val service = mock(PaymentTaskService::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneId.of("Asia/Shanghai"))
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setup() {
        mvc = MockMvcBuilders.standaloneSetup(AdminPaymentTaskController(service, ResponseBuilder(), clock))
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
        `when`(service.list(99, 1, 5, OutboxEvent.Status.NEEDS_REPLAY, 42))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(1, 5), 5))

        mvc.perform(
            get("/admin/api/payment-tasks").param("page", "1").param("size", "5")
                .param("status", "NEEDS_REPLAY").param("order_id", "42"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.page").value(1))

        verify(service).list(99, 1, 5, OutboxEvent.Status.NEEDS_REPLAY, 42)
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
        listOf("page" to "-1", "size" to "0", "size" to "101", "status" to "UNKNOWN", "order_id" to "0").forEach { (name, value) ->
            mvc.perform(get("/admin/api/payment-tasks").param(name, value)).andExpect(status().isBadRequest)
        }
        verifyNoInteractions(service)
    }
}
