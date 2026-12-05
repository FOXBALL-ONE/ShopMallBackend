package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME

/** @folder 管理端/订单设置 */
@RestController
@RequestMapping("/admin/api/order-settings")
class AdminOrderSettingsController(
    private val settingsService: OrderAutoReceiptSettingsService,
    private val builder: ResponseBuilder,
) {
    /** @api 获取当前自动收货设置 */
    @GetMapping
    fun getSettings(@AuthenticationPrincipal adminId: Long): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("auto_receipt_days") val autoReceiptDays: Int,
            @param:JsonProperty("settings_id") val settingsId: String,
            val version: Long,
            @param:JsonProperty("effective_from") val effectiveFrom: String,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val settings = settingsService.getSettings(adminId)
        val rs = Response(
            autoReceiptDays = settings.policy.autoReceiptDays,
            settingsId = settings.settingsId,
            version = settings.version,
            effectiveFrom = settings.policy.effectiveFrom.format(ISO_LOCAL_DATE_TIME),
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 保存适用于新订单的自动收货期限 */
    @PutMapping
    fun updateSettings(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("auto_receipt_days") autoReceiptDays: String,
        @RequestParam("expected_settings_id") expectedSettingsId: String,
        @RequestParam("expected_version") expectedVersion: Long,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("auto_receipt_days") val autoReceiptDays: Int,
            @param:JsonProperty("settings_id") val settingsId: String,
            val version: Long,
            @param:JsonProperty("effective_from") val effectiveFrom: String,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val days = autoReceiptDays.toIntOrNull()
            ?: throw ParamErrorException("auto_receipt_days 必须是 1 至 365 的整数")
        val settings = settingsService.updateSettings(adminId, days, expectedSettingsId, expectedVersion)
        val rs = Response(
            autoReceiptDays = settings.policy.autoReceiptDays,
            settingsId = settings.settingsId,
            version = settings.version,
            effectiveFrom = settings.policy.effectiveFrom.format(ISO_LOCAL_DATE_TIME),
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }
}
