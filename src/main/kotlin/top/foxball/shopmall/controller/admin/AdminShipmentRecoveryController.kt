package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.service.ShipmentRecoveryService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder

/** @folder 管理端/物流/运单恢复 */
@RestController
@RequestMapping("/admin/api/shipments")
class AdminShipmentRecoveryController(
    private val shipmentRecoveryService: ShipmentRecoveryService,
    private val builder: ResponseBuilder,
) {
    /** @api 获取运单异步任务恢复状态 */
    @GetMapping("/{shipment_no}/recovery")
    fun getRecovery(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("shipment_no") shipmentNo: String,
    ): ResponseEntity<Response> {
        data class Response(
            val retryable: Boolean,
            @param:JsonProperty("task_status") val taskStatus: String?,
            @param:JsonProperty("last_error_code") val lastErrorCode: String?,
            @param:JsonProperty("task_type") val taskType: String?,
            @param:JsonProperty("mail_review_task_ids") val mailReviewTaskIds: List<Long>,
        )

        val status = shipmentRecoveryService.get(adminId, shipmentNo)
        val rs = Response(
            retryable = status.retryable,
            taskStatus = status.taskStatus?.name,
            lastErrorCode = status.lastErrorCode,
            taskType = status.taskType,
            mailReviewTaskIds = status.mailReviewTaskIds,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 重试已耗尽的运单异步任务 */
    @PostMapping("/{shipment_no}/recovery")
    fun retry(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("shipment_no") shipmentNo: String,
        @RequestParam("reason")
        @NotBlank(message = "reason 不能全为空白")
        @Size(min = 1, max = 200, message = "reason 必须为 1 到 200 个字符")
        reason: String,
    ): ResponseEntity<Response> {
        data class Response(
            val retryable: Boolean,
            @param:JsonProperty("task_status") val taskStatus: String?,
            @param:JsonProperty("last_error_code") val lastErrorCode: String?,
            @param:JsonProperty("task_type") val taskType: String?,
            @param:JsonProperty("mail_review_task_ids") val mailReviewTaskIds: List<Long>,
        )

        val status = shipmentRecoveryService.retry(adminId, shipmentNo, reason)
        val rs = Response(
            retryable = status.retryable,
            taskStatus = status.taskStatus?.name,
            lastErrorCode = status.lastErrorCode,
            taskType = status.taskType,
            mailReviewTaskIds = status.mailReviewTaskIds,
        )
        return builder.ok().data(rs).build()
    }
}
