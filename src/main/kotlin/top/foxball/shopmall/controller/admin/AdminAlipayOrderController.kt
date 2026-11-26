package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder

@RestController
@RequestMapping("/admin/api/orders")
class AdminAlipayOrderController(
    private val adminAccess: AdminAccessService,
    private val payments: AlipayOrderPaymentService,
    private val builder: ResponseBuilder,
) {
    @PostMapping("/{order_no}/alipay/confirm-unpaid", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun confirmUnpaid(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("order_no") orderNo: String,
        @RequestParam("channel_result") channelResult: AlipayOrderPaymentService.UnpaidChannelResult,
        @RequestParam("channel_verified") channelVerified: Boolean,
        @RequestParam("reason") reason: String,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("order_no")
            val orderNo: String,
            @param:JsonProperty("order_status")
            val orderStatus: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
        )

        adminAccess.requireAdmin(adminId)
        if (!channelVerified) throw ParamErrorException("请确认已在支付宝商家平台核对所选结果及资金流水")
        val order = payments.confirmExpiredUnpaid(adminId, orderNo, channelResult, reason)
        val rs = Response(order.orderNo, order.status.name, order.paymentStatus.name)
        return builder.ok().data(rs).build()
    }
}
