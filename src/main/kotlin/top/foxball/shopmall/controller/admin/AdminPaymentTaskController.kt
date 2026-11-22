package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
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
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.Clock
import java.time.LocalDateTime
import java.math.BigDecimal

/** @folder 管理端/支付任务 */
@RestController
@RequestMapping("/admin/api/payment-tasks")
class AdminPaymentTaskController(
    private val paymentTaskService: PaymentTaskService,
    private val builder: ResponseBuilder,
    private val clock: Clock,
) {
    /** @api 获取支付恢复任务列表 */
    @GetMapping
    fun list(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("page", defaultValue = "0") @Min(0) page: Int,
        @RequestParam("size", defaultValue = "20") @Min(1) @Max(100) size: Int,
        @RequestParam("status", required = false) status: OutboxEvent.Status?,
        @RequestParam("order_id", required = false) @Min(1) orderId: Long?,
    ): ResponseEntity<Response> {
        data class InventoryReviewData(
            @param:JsonProperty("order_id") val orderId: Long,
            @param:JsonProperty("order_no") val orderNo: String?,
            @param:JsonProperty("order_item_id") val orderItemId: Long?,
            @param:JsonProperty("variant_id") val variantId: Long,
            val quantity: Int,
            val operation: String,
        )

        data class DisputeData(
            @param:JsonProperty("dispute_id") val disputeId: String,
            @param:JsonProperty("provider_status") val providerStatus: String,
            val amount: BigDecimal,
            val currency: String,
            val reason: String?,
            @param:JsonProperty("respond_by") val respondBy: LocalDateTime?,
        )

        data class TaskData(
            val id: Long,
            @param:JsonProperty("aggregate_type") val aggregateType: String,
            @param:JsonProperty("aggregate_id") val aggregateId: Long,
            @param:JsonProperty("event_type") val eventType: String,
            val status: String,
            val attempts: Int,
            @param:JsonProperty("created_at") val createdAt: LocalDateTime?,
            @param:JsonProperty("next_attempt_at") val nextAttemptAt: LocalDateTime?,
            @param:JsonProperty("last_error_code") val lastErrorCode: String?,
            @param:JsonProperty("last_replayed_at") val lastReplayedAt: LocalDateTime?,
            @param:JsonProperty("last_replayed_by") val lastReplayedBy: Long?,
            @param:JsonProperty("inventory_review") val inventoryReview: InventoryReviewData?,
            @param:JsonProperty("resolved_at") val resolvedAt: LocalDateTime?,
            @param:JsonProperty("resolved_by") val resolvedBy: Long?,
            val dispute: DisputeData?,
        )

        data class Response(val items: List<TaskData>, val total: Long, val page: Int, val size: Int)

        val tasks = paymentTaskService.list(adminId, page, size, status, orderId)
        val rs = Response(
            items = tasks.content.map {
                val inventoryReview = if (it.eventType == PaymentInventoryReview.EVENT_TYPE) {
                    PaymentInventoryReview.decodeOrNull(it.payload, it.aggregateId)
                } else null
                val resolved = it.eventType == PaymentInventoryReview.EVENT_TYPE && PaymentInventoryReview.isResolved(it)
                val dispute = if (it.eventType == PaymentTaskScope.DISPUTE_EVENT_TYPE) {
                    PaymentDisputeCase.decodeOrNull(it.payload)
                } else null
                TaskData(
                    id = requireNotNull(it.id),
                    aggregateType = it.aggregateType,
                    aggregateId = it.aggregateId,
                    eventType = it.eventType,
                    status = it.status.name,
                    attempts = it.attempts,
                    createdAt = it.createdAt?.let { value -> LocalDateTime.ofInstant(value, clock.zone) },
                    nextAttemptAt = it.nextAttemptAt?.let { value -> LocalDateTime.ofInstant(value, clock.zone) },
                    lastErrorCode = it.lastErrorCode,
                    lastReplayedAt = it.lastReplayedAt.takeUnless { resolved },
                    lastReplayedBy = it.lastReplayedBy.takeUnless { resolved },
                    inventoryReview = inventoryReview?.let { review ->
                        InventoryReviewData(
                            review.orderId, review.orderNo, review.orderItemId, review.variantId,
                            review.quantity, review.operation.name,
                        )
                    },
                    resolvedAt = it.lastReplayedAt.takeIf { resolved },
                    resolvedBy = it.lastReplayedBy.takeIf { resolved },
                    dispute = dispute?.let { case ->
                        DisputeData(case.disputeId, case.providerStatus, case.amount, case.currency, case.reason, case.respondBy)
                    },
                )
            },
            total = tasks.totalElements,
            page = tasks.number,
            size = tasks.size,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 获取支付恢复任务汇总 */
    @GetMapping("/summary")
    fun summary(@AuthenticationPrincipal adminId: Long): ResponseEntity<Response> {
        data class Response(
            val pending: Long,
            val failed: Long,
            @param:JsonProperty("needs_replay") val needsReplay: Long,
            val dead: Long,
            @param:JsonProperty("inventory_review") val inventoryReview: Long,
        )

        val summary = paymentTaskService.summary(adminId)
        val rs = Response(summary.pending, summary.failed, summary.needsReplay, summary.dead, summary.inventoryReview)
        return builder.ok().data(rs).build()
    }

    /** @api 重试失败支付任务 */
    @PostMapping("/{task_id}/retry")
    fun retry(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("task_id") @Min(1) taskId: Long,
        @RequestParam("reason")
        @NotBlank(message = "reason 不能全为空白")
        @Size(min = 1, max = 200, message = "reason 必须为 1 到 200 个字符")
        reason: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            val status: String,
            val attempts: Int,
            @param:JsonProperty("replayed_at") val replayedAt: LocalDateTime,
            @param:JsonProperty("replayed_by") val replayedBy: Long,
        )

        val task = paymentTaskService.retry(adminId, taskId, reason)
        val rs = Response(
            id = requireNotNull(task.id),
            status = task.status.name,
            attempts = task.attempts,
            replayedAt = requireNotNull(task.lastReplayedAt),
            replayedBy = requireNotNull(task.lastReplayedBy),
        )
        return builder.ok().data(rs).build()
    }

    /** @api 确认库存差异已人工核对并结案 */
    @PostMapping("/{task_id}/resolve")
    fun resolveInventoryReview(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("task_id") @Min(1) taskId: Long,
        @RequestParam("reason")
        @NotBlank(message = "reason 不能全为空白")
        @Size(min = 1, max = 200, message = "reason 必须为 1 到 200 个字符")
        reason: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            val status: String,
            @param:JsonProperty("resolved_at") val resolvedAt: LocalDateTime,
            @param:JsonProperty("resolved_by") val resolvedBy: Long,
        )

        val task = paymentTaskService.resolveInventoryReview(adminId, taskId, reason)
        val rs = Response(
            id = requireNotNull(task.id),
            status = task.status.name,
            resolvedAt = requireNotNull(task.lastReplayedAt),
            resolvedBy = requireNotNull(task.lastReplayedBy),
        )
        return builder.ok().data(rs).build()
    }
}
