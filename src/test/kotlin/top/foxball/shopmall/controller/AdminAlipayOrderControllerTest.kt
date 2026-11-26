package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminAlipayOrderController
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService.UnpaidChannelResult
import top.foxball.shopmall.shared.ResponseBuilder

class AdminAlipayOrderControllerTest {
    private val adminAccess = mock(AdminAccessService::class.java)
    private val payments = mock(AlipayOrderPaymentService::class.java)
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.standaloneSetup(AdminAlipayOrderController(adminAccess, payments, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    @AfterEach
    fun clearSecurityContext() = SecurityContextHolder.clearContext()

    @Test
    fun `authorized operator attests the channel evidence and receives the cancelled statuses`() {
        val order = mock(OrderEntity::class.java)
        `when`(order.orderNo).thenReturn("ORDER-7")
        `when`(order.status).thenReturn(OrderStatus.CANCELLED)
        `when`(order.paymentStatus).thenReturn(OrderPaymentStatus.CANCELLED)
        `when`(payments.confirmExpiredUnpaid(99, "ORDER-7", UnpaidChannelResult.CLOSED_UNPAID, EVIDENCE)).thenReturn(order)

        mvc.perform(request(verified = true))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORDER-7"))
            .andExpect(jsonPath("$.data.order_status").value("CANCELLED"))
            .andExpect(jsonPath("$.data.payment_status").value("CANCELLED"))

        verify(adminAccess).requireAdmin(99)
        verify(payments).confirmExpiredUnpaid(99, "ORDER-7", UnpaidChannelResult.CLOSED_UNPAID, EVIDENCE)
    }

    @Test
    fun `an unauthorized operator cannot reach payment handling`() {
        doThrow(ForbiddenException()).`when`(adminAccess).requireAdmin(99)

        mvc.perform(request(verified = true)).andExpect(status().isForbidden)

        verifyNoInteractions(payments)
    }

    @Test
    fun `channel verification attestation is required`() {
        mvc.perform(request(verified = false)).andExpect(status().isBadRequest)

        verifyNoInteractions(payments)
    }

    private fun request(verified: Boolean) =
        post("/admin/api/orders/ORDER-7/alipay/confirm-unpaid")
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .formField("channel_result", "CLOSED_UNPAID")
            .formField("channel_verified", verified.toString())
            .formField("reason", EVIDENCE)

    private companion object {
        const val EVIDENCE = "商家平台显示未付关闭，已按商户订单号复核资金流水"
    }
}
