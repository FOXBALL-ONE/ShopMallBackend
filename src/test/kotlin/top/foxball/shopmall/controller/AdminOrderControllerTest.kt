package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoMoreInteractions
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
import org.mockito.Mockito.verify
import top.foxball.shopmall.controller.admin.AdminOrderController
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.AdminOrderDetails
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.AdminOrderPaymentView
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.OrderRefundStatusView
import top.foxball.shopmall.service.OrderService
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal

class AdminOrderControllerTest {
    private val orders = mock(OrderService::class.java)
    private val payments = mock(OrderPaymentService::class.java)
    private val users = mock(UserService::class.java)
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.standaloneSetup(AdminOrderController(orders, payments, users, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `Alipay lookup and reconciliation use different service operations`() {
        val observation = AdminOrderPaymentView(
            orderNo = "ORDER-7",
            orderStatus = OrderStatus.PENDING_PAYMENT,
            provider = PaymentProviderId("alipay"),
            providerStatus = PaymentStatus.SUCCEEDED,
            querySource = AdminOrderPaymentQuerySource.ALIPAY_TRADE,
            paymentIntentId = null,
            checkoutSessionId = null,
            paymentIntentStatus = null,
            checkoutSessionStatus = null,
            checkoutPaymentStatus = null,
            amount = PaymentAmount(BigDecimal("12.50"), "CNY"),
            amountMatchesOrder = true,
            failureCode = null,
            failureMessage = null,
            providerTradeNo = "alipay-trade",
            merchantTradeNo = "ORDER-7",
            rawStatus = "TRADE_SUCCESS",
        )
        `when`(payments.queryAdminPaymentStatus(99L, "ORDER-7")).thenReturn(observation)
        `when`(payments.reconcileAdminPayment(99L, "ORDER-7")).thenReturn(
            observation.copy(orderStatus = OrderStatus.PAID, paymentStatus = OrderPaymentStatus.PAID),
        )

        mvc.perform(post("/admin/api/orders/ORDER-7/payment-status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_status").value("PENDING_PAYMENT"))
            .andExpect(jsonPath("$.data.merchant_trade_no").value("ORDER-7"))
            .andExpect(jsonPath("$.data.provider_trade_no").value("alipay-trade"))
            .andExpect(jsonPath("$.data.provider_raw_status").value("TRADE_SUCCESS"))
            .andExpect(jsonPath("$.data.currency").value("CNY"))
            .andExpect(jsonPath("$.data.amount").value(12.5))
            .andExpect(jsonPath("$.data.amount_matches_order").value(true))
        verify(payments).queryAdminPaymentStatus(99L, "ORDER-7")
        verifyNoMoreInteractions(payments, orders)

        mvc.perform(post("/admin/api/orders/ORDER-7/reconcile-payment"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.payment_status").value("PAID"))
        verify(payments).reconcileAdminPayment(99L, "ORDER-7")
        verifyNoMoreInteractions(payments, orders)
    }

    @Test
    fun `Alipay pending refunds expose merchant association and request identity without confirmed amount`() {
        val order = OrderEntity(
            id = 7L, orderNo = "ORDER-7", customerId = 26L, currency = "CNY",
            status = OrderStatus.REFUNDING, paymentStatus = OrderPaymentStatus.REFUNDING,
            paymentProvider = "alipay", alipaySellerId = "2088000000000000", refundAttemptKey = "refund-attempt",
        )
        `when`(orders.getAdmin(99L, "ORDER-7")).thenReturn(AdminOrderDetails(order, emptyList(), emptyMap()))
        `when`(users.getUsernameById(26L)).thenReturn("customer")
        `when`(payments.queryAdminRefundStatus(99L, "ORDER-7")).thenReturn(
            OrderRefundStatusView(
                orderNo = "ORDER-7", orderStatus = order.status, paymentStatus = order.paymentStatus,
                stripeRefundId = null, providerRefundStatus = "PENDING", refundAmount = null,
                amountMatchesOrder = null, providerRefundId = "refund-attempt", paymentProvider = "alipay",
            ),
        )

        mvc.perform(get("/admin/api/orders/ORDER-7"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.alipay_seller_id").value("2088000000000000"))
            .andExpect(jsonPath("$.data.provider_refund_id").value("refund-attempt"))
        mvc.perform(post("/admin/api/orders/ORDER-7/refund-status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.provider_refund_id").value("refund-attempt"))
            .andExpect(jsonPath("$.data.provider_refund_status").value("PENDING"))
            .andExpect(jsonPath("$.data.currency").value("CNY"))
            .andExpect(jsonPath("$.data.refund_amount").doesNotExist())
            .andExpect(jsonPath("$.data.refunds").isEmpty)
    }

    @Test
    fun `payment endpoints propagate administrator authorization denials`() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(26L, null)
        `when`(payments.queryAdminPaymentStatus(26L, "ORDER-7")).thenThrow(ForbiddenException())
        `when`(payments.reconcileAdminPayment(26L, "ORDER-7")).thenThrow(ForbiddenException())
        `when`(payments.queryAdminRefundStatus(26L, "ORDER-7")).thenThrow(ForbiddenException())
        `when`(orders.refund(26L, "ORDER-7", null, null)).thenThrow(ForbiddenException())

        for (action in listOf("payment-status", "reconcile-payment", "refund-status", "refund")) {
            mvc.perform(post("/admin/api/orders/ORDER-7/$action")).andExpect(status().isForbidden)
        }
    }
}
