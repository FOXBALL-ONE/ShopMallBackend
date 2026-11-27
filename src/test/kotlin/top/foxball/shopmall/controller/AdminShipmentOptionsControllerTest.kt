package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminShipmentController
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.ShipmentCarrierOption
import top.foxball.shopmall.service.ShipmentOptions
import top.foxball.shopmall.service.ShipmentService
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.shared.ResponseBuilder

class AdminShipmentOptionsControllerTest {
    private lateinit var shipmentService: ShipmentService
    private lateinit var userService: UserService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        shipmentService = mock(ShipmentService::class.java)
        userService = mock(UserService::class.java)
        mockMvc = MockMvcBuilders.standaloneSetup(
            AdminShipmentController(shipmentService, userService, ResponseBuilder()),
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `shipment options uses snake case and the registered carrier capabilities`() {
        authenticate(99L)
        `when`(shipmentService.shipmentOptions("ORD-1", 99L)).thenReturn(
            ShipmentOptions(
                canCreate = true,
                canDispatch = false,
                blockReason = "订单存在 Stripe 支付争议，请先在支付任务中核查",
                carriers = listOf(
                    ShipmentCarrierOption(CarrierCode.MANUAL, requiresTrackingNo = true),
                    ShipmentCarrierOption(CarrierCode.FOUR_PX, requiresTrackingNo = false),
                ),
            ),
        )

        mockMvc.perform(get("/admin/api/orders/ORD-1/shipment-options"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.can_create").value(true))
            .andExpect(jsonPath("$.data.can_dispatch").value(false))
            .andExpect(jsonPath("$.data.block_reason").value("订单存在 Stripe 支付争议，请先在支付任务中核查"))
            .andExpect(jsonPath("$.data.carriers[0].carrier_code").value("manual"))
            .andExpect(jsonPath("$.data.carriers[0].requires_tracking_no").value(true))
            .andExpect(jsonPath("$.data.carriers[1].carrier_code").value("4px"))
            .andExpect(jsonPath("$.data.carriers[1].requires_tracking_no").value(false))

        verify(shipmentService).shipmentOptions("ORD-1", 99L)
    }

    private fun authenticate(adminId: Long) {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(adminId, null)
    }
}
