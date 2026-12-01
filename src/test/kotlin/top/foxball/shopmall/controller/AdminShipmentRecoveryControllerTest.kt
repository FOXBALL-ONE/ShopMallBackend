package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminShipmentRecoveryController
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.ShipmentRecoveryService
import top.foxball.shopmall.service.ShipmentRecoveryStatus
import top.foxball.shopmall.shared.ResponseBuilder

class AdminShipmentRecoveryControllerTest {
    private val service = mock(ShipmentRecoveryService::class.java)
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setup() {
        mvc = MockMvcBuilders.standaloneSetup(AdminShipmentRecoveryController(service, ResponseBuilder()))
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
    fun `get returns snake case recovery metadata`() {
        `when`(service.get(99, "S-1")).thenReturn(
            ShipmentRecoveryStatus(
                retryable = true,
                taskStatus = OutboxEvent.Status.NEEDS_REPLAY,
                lastErrorCode = "CarrierException",
                taskType = "SHIPMENT_CANCEL_REQUESTED",
                mailReviewTaskIds = listOf(12, 9),
            ),
        )

        mvc.perform(get("/admin/api/shipments/S-1/recovery"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.retryable").value(true))
            .andExpect(jsonPath("$.data.task_status").value("NEEDS_REPLAY"))
            .andExpect(jsonPath("$.data.last_error_code").value("CarrierException"))
            .andExpect(jsonPath("$.data.task_type").value("SHIPMENT_CANCEL_REQUESTED"))
            .andExpect(jsonPath("$.data.mail_review_task_ids[0]").value(12))
            .andExpect(jsonPath("$.data.mail_review_task_ids[1]").value(9))

        verify(service).get(99, "S-1")
    }

    @Test
    fun `post binds form reason and returns reset task status`() {
        `when`(service.retry(99, "S-1", "已核对承运商状态")).thenReturn(
            ShipmentRecoveryStatus(
                retryable = false,
                taskStatus = OutboxEvent.Status.PENDING,
                lastErrorCode = null,
                taskType = "SHIPMENT_LABEL_REQUESTED",
            ),
        )

        mvc.perform(
            post("/admin/api/shipments/S-1/recovery")
                .contentType("application/x-www-form-urlencoded")
                .param("reason", "已核对承运商状态"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.retryable").value(false))
            .andExpect(jsonPath("$.data.task_status").value("PENDING"))
            .andExpect(jsonPath("$.data.last_error_code").doesNotExist())
            .andExpect(jsonPath("$.data.task_type").value("SHIPMENT_LABEL_REQUESTED"))
            .andExpect(jsonPath("$.data.mail_review_task_ids").isEmpty)

        verify(service).retry(99, "S-1", "已核对承运商状态")
    }

    @Test
    fun `post rejects missing blank and oversized reasons before calling service`() {
        mvc.perform(post("/admin/api/shipments/S-1/recovery"))
            .andExpect(status().isBadRequest)
        mvc.perform(post("/admin/api/shipments/S-1/recovery").param("reason", " "))
            .andExpect(status().isBadRequest)
        mvc.perform(post("/admin/api/shipments/S-1/recovery").param("reason", "x".repeat(201)))
            .andExpect(status().isBadRequest)

        verifyNoInteractions(service)
    }
}
