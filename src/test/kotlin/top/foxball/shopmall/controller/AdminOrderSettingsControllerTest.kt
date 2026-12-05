package top.foxball.shopmall.controller

import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminOrderSettingsController
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsService
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDateTime
import java.time.ZoneOffset

class AdminOrderSettingsControllerTest {
    private val redis = mock(StringRedisTemplate::class.java)
    private val adminAccess = mock(AdminAccessService::class.java)
    private val mockMvc: MockMvc = MockMvcBuilders.standaloneSetup(
        AdminOrderSettingsController(OrderAutoReceiptSettingsService(redis, adminAccess), ResponseBuilder()),
    )
        .setControllerAdvice(GlobalExceptionHandler())
        .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
        .build()

    @BeforeEach
    fun authenticate() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(42L, null, "ROLE_ADMIN")
    }

    @AfterEach
    fun clearAuthentication() = SecurityContextHolder.clearContext()

    @Test
    fun `GET returns the initial settings with the exact wire fields and nullable operator`() {
        `when`(redis.execute<String>(any(), eq(KEYS), eq("load"), anyString(), eq("30"))).thenReturn(INITIAL)

        mockMvc.perform(get(PATH))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.auto_receipt_days").value(30))
            .andExpect(jsonPath("$.data.settings_id").value(SETTINGS_ID))
            .andExpect(jsonPath("$.data.version").value(1))
            .andExpect(jsonPath("$.data.effective_from").value("2026-12-03T15:06:07.123456"))
            .andExpect(jsonPath("$.data.updated_by").value(nullValue()))
    }

    @Test
    fun `PUT saves the requested days and returns the persisted settings`() {
        `when`(redis.execute<String>(any(), eq(KEYS), eq("inspect"))).thenReturn(INITIAL)
        `when`(redis.execute<String>(any(), eq(KEYS), eq("append"), eq(INITIAL), eq("365"), eq("42")))
            .thenReturn("$INITIAL\n$SECONDS|123457|365|30|42")

        mockMvc.perform(save("365"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.auto_receipt_days").value(365))
            .andExpect(jsonPath("$.data.settings_id").value(SETTINGS_ID))
            .andExpect(jsonPath("$.data.version").value(2))
            .andExpect(jsonPath("$.data.effective_from").value("2026-12-03T15:06:07.123457"))
            .andExpect(jsonPath("$.data.updated_by").value(42))
    }

    @Test
    fun `PUT rejects invalid days and missing preconditions before touching Redis`() {
        for (days in listOf("0", "366", "1.5", "0x10")) {
            mockMvc.perform(save(days))
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.message").value("auto_receipt_days 必须是 1 至 365 的整数"))
        }
        mockMvc.perform(put(PATH).param("auto_receipt_days", "1").param("expected_version", "1"))
            .andExpect(status().isBadRequest)
        mockMvc.perform(put(PATH).param("auto_receipt_days", "1").param("expected_settings_id", SETTINGS_ID))
            .andExpect(status().isBadRequest)
        verifyNoInteractions(redis)
    }

    @Test
    fun `GET and PUT require current admin access before touching Redis`() {
        doThrow(ForbiddenException()).`when`(adminAccess).requireAdmin(42L)

        mockMvc.perform(get(PATH)).andExpect(status().isForbidden)
        mockMvc.perform(save("1")).andExpect(status().isForbidden)
        verifyNoInteractions(redis)
    }

    @Test
    fun `PUT returns 409 on a stale generation or version`() {
        `when`(redis.execute<String>(any(), eq(KEYS), eq("inspect"))).thenReturn(INITIAL)

        mockMvc.perform(save("1", settingsId = "another-generation")).andExpect(status().isConflict)
        mockMvc.perform(save("1", version = "0")).andExpect(status().isConflict)
    }

    @Test
    fun `GET and PUT return 503 on store failure or corrupt history`() {
        `when`(redis.execute<String>(any(), eq(KEYS), eq("load"), anyString(), eq("30")))
            .thenThrow(RedisConnectionFailureException("offline"))
        `when`(redis.execute<String>(any(), eq(KEYS), eq("inspect"))).thenReturn("$INITIAL\ntruncated")

        mockMvc.perform(get(PATH)).andExpect(status().isServiceUnavailable)
        mockMvc.perform(save("1")).andExpect(status().isServiceUnavailable)
    }

    private fun save(days: String, settingsId: String = SETTINGS_ID, version: String = "1") =
        put(PATH)
            .param("auto_receipt_days", days)
            .param("expected_settings_id", settingsId)
            .param("expected_version", version)

    private companion object {
        const val PATH = "/admin/api/order-settings"
        const val SETTINGS_ID = "7cac781d-67c5-4425-904f-5c8e6420cbc2"
        val KEYS = listOf(OrderAutoReceiptSettingsService.HISTORY_KEY, OrderAutoReceiptSettingsService.CHECKSUM_KEY)
        val SECONDS = LocalDateTime.parse("2026-12-03T15:06:07").toEpochSecond(ZoneOffset.UTC)
        val INITIAL = "$SETTINGS_ID\n$SECONDS|123456|30||"
    }
}
