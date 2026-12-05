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
import top.foxball.shopmall.service.MailReviewOutcome
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.service.impl.OutboxDeliveryMarkers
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
    private val alipayPayments: AlipayOrderPaymentService,
) {
    /** @api 获取支付恢复任务列表 */
    @GetMapping
    fun list(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("page", defaultValue = "0") @Min(0) page: Int,
        @RequestParam("size", defaultValue = "20") @Min(1) @Max(100) size: Int,
        @RequestParam("status", required = false) status: OutboxEvent.Status?,
        @RequestParam("order_id", required = false) @Min(1) orderId: Long?,
        @RequestParam("task_id", required = false) @Min(1) taskId: Long?,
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

        data class MailReviewData(
            val version: String,
            @param:JsonProperty("attempt_id") val attemptId: String?,
            @param:JsonProperty("refund_id") val refundId: String?,
            @param:JsonProperty("refund_amount") val refundAmount: BigDecimal?,
            @param:JsonProperty("refund_currency") val refundCurrency: String?,
            @param:JsonProperty("refund_status") val refundStatus: String?,
            @param:JsonProperty("can_requeue") val canRequeue: Boolean,
        )

        data class AlipayRefundRejectionData(
            @param:JsonProperty("refund_attempt_key") val refundAttemptKey: String,
            @param:JsonProperty("channel_code") val channelCode: String,
            @param:JsonProperty("error_code") val errorCode: String,
            @param:JsonProperty("can_restore_fulfillment") val canRestoreFulfillment: Boolean,
            @param:JsonProperty("resolution_reason") val resolutionReason: String?,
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
            @param:JsonProperty("can_resolve_inventory_review") val canResolveInventoryReview: Boolean,
            @param:JsonProperty("resolved_at") val resolvedAt: LocalDateTime?,
            @param:JsonProperty("resolved_by") val resolvedBy: Long?,
            @param:JsonProperty("replay_block_reason") val replayBlockReason: String?,
            @param:JsonProperty("mail_review") val mailReview: MailReviewData?,
            @param:JsonProperty("mail_review_closed") val mailReviewClosed: Boolean,
            @param:JsonProperty("alipay_refund_rejection") val alipayRefundRejection: AlipayRefundRejectionData?,
            val dispute: DisputeData?,
        )

        data class Response(val items: List<TaskData>, val total: Long, val page: Int, val size: Int)

        val tasks = paymentTaskService.list(adminId, page, size, status, orderId, taskId)
        val rs = Response(
            items = tasks.content.map {
                val inventoryReview = if (it.eventType == PaymentInventoryReview.EVENT_TYPE) {
                    PaymentInventoryReview.decodeOrNull(it.payload, it.aggregateId)
                } else null
                val mailReviewClosed = OutboxMailReview.isResolved(it)
                val resolved = mailReviewClosed ||
                    it.eventType == PaymentInventoryReview.EVENT_TYPE && PaymentInventoryReview.isResolved(it) ||
                    it.eventType == PaymentTaskScope.ALIPAY_REFUND_REJECTED &&
                    it.lastErrorCode == PaymentTaskScope.ALIPAY_REFUND_RESTORED
                val replayBlockReason = if (it.status in PaymentTaskScope.failedStatuses) {
                    OutboxMailReview.replayBlockReason(it)
                } else null
                val mailReview = replayBlockReason?.let { _ ->
                    val snapshot = OutboxMailReview.refundSnapshot(it)
                    val taskId = requireNotNull(it.id)
                    MailReviewData(
                        version = OutboxMailReview.version(it),
                        attemptId = it.lastErrorCode?.takeIf { code -> code.startsWith(OutboxMailReview.UNCERTAIN_PREFIX) }
                            ?.removePrefix(OutboxMailReview.UNCERTAIN_PREFIX)?.let { record ->
                                OutboxMailReview.attemptId(taskId, record)
                            },
                        refundId = snapshot?.refund?.providerRefundId,
                        refundAmount = snapshot?.refund?.amount?.value,
                        refundCurrency = snapshot?.refund?.amount?.currency,
                        refundStatus = snapshot?.refund?.status?.name,
                        canRequeue = snapshot != null,
                    )
                }
                val dispute = if (it.eventType == PaymentTaskScope.DISPUTE_EVENT_TYPE) {
                    PaymentDisputeCase.decodeOrNull(it.payload)
                } else null
                TaskData(
                    id = requireNotNull(it.id),
                    aggregateType = it.aggregateType,
                    aggregateId = it.aggregateId,
                    eventType = it.eventType,
                    status = PaymentTaskScope.displayStatus(it).name,
                    attempts = it.attempts,
                    createdAt = it.createdAt?.let { value -> LocalDateTime.ofInstant(value, clock.zone) },
                    nextAttemptAt = it.nextAttemptAt?.let { value -> LocalDateTime.ofInstant(value, clock.zone) },
                    lastErrorCode = when {
                        replayBlockReason == null -> OutboxDeliveryMarkers.publicErrorCode(it.lastErrorCode)
                        it.lastErrorCode == PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE -> it.lastErrorCode
                        OutboxMailReview.uncertain(it.lastErrorCode) -> OutboxMailReview.UNCERTAIN_ERROR
                        else -> PaymentRefundNoticeCodec.UNRECOVERABLE_ERROR_CODE
                    },
                    lastReplayedAt = it.lastReplayedAt.takeUnless { resolved },
                    lastReplayedBy = it.lastReplayedBy.takeUnless { resolved },
                    inventoryReview = inventoryReview?.let { review ->
                        InventoryReviewData(
                            review.orderId, review.orderNo, review.orderItemId, review.variantId,
                            review.quantity, review.operation.name,
                        )
                    },
                    canResolveInventoryReview = PaymentTaskScope.canResolveInventoryReview(it),
                    resolvedAt = it.lastReplayedAt.takeIf { resolved },
                    resolvedBy = it.lastReplayedBy.takeIf { resolved },
                    replayBlockReason = replayBlockReason,
                    mailReview = mailReview,
                    mailReviewClosed = mailReviewClosed,
                    alipayRefundRejection = PaymentTaskScope.alipayRejection(it)?.let { rejection ->
                        AlipayRefundRejectionData(
                            rejection.refundAttemptKey, rejection.channelCode, rejection.errorCode,
                            PaymentTaskScope.isOpenAlipayRejection(it), rejection.resolutionReason,
                        )
                    },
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

    @PostMapping("/{task_id}/restore-alipay-fulfillment")
    fun restoreAlipayFulfillment(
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

        val task = alipayPayments.restoreFulfillmentAfterRefundRejection(adminId, taskId, reason)
        val rs = Response(
            id = requireNotNull(task.id),
            status = task.status.name,
            resolvedAt = requireNotNull(task.lastReplayedAt),
            resolvedBy = requireNotNull(task.lastReplayedBy),
        )
        return builder.ok().data(rs).build()
    }

    /** @api 按任务读取邮件核查与重试审计 */
    @GetMapping("/{task_id}/mail-review-history")
    fun mailReviewHistory(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("task_id") @Min(1) taskId: Long,
        @RequestParam("page", defaultValue = "0") @Min(0) page: Int,
        @RequestParam("size", defaultValue = "20") @Min(1) @Max(100) size: Int,
    ): ResponseEntity<Response> {
        data class AuditData(
            val id: Long,
            val outcome: MailReviewOutcome?,
            val reason: String,
            @param:JsonProperty("operator_id") val operatorId: Long,
            @param:JsonProperty("acted_at") val actedAt: LocalDateTime,
            @param:JsonProperty("previous_status") val previousStatus: String,
            @param:JsonProperty("previous_attempts") val previousAttempts: Int,
        )

        data class Response(val items: List<AuditData>, val total: Long, val page: Int, val size: Int)

        val audits = paymentTaskService.mailReviewHistory(adminId, taskId, page, size)
        val rs = Response(
            items = audits.content.map { audit ->
                val outcome = OutboxMailReview.auditOutcome(audit.reason)
                AuditData(
                    id = requireNotNull(audit.id),
                    outcome = outcome,
                    reason = if (outcome == null) audit.reason else audit.reason.removePrefix("${outcome.auditMarker} "),
                    operatorId = audit.operatorId,
                    actedAt = audit.replayedAt,
                    previousStatus = audit.previousStatus.name,
                    previousAttempts = audit.previousAttempts,
                )
            },
            total = audits.totalElements,
            page = audits.number,
            size = audits.size,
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

    /** @api 核查邮件投递后结案或安排已确认未发出的退款通知 */
    @PostMapping("/{task_id}/review-mail")
    fun reviewMail(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("task_id") @Min(1) taskId: Long,
        @RequestParam("outcome") outcome: MailReviewOutcome,
        @RequestParam("review_version") @Size(min = 64, max = 64) reviewVersion: String,
        @RequestParam("verified") verified: Boolean,
        @RequestParam("reason")
        @NotBlank(message = "reason 不能全为空白")
        @Size(min = 1, max = 160, message = "reason 必须为 1 到 160 个字符")
        reason: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            val status: String,
            @param:JsonProperty("reviewed_at") val reviewedAt: LocalDateTime,
            @param:JsonProperty("reviewed_by") val reviewedBy: Long,
        )

        val task = paymentTaskService.reviewMail(adminId, taskId, outcome, reviewVersion, verified, reason)
        val rs = Response(
            id = requireNotNull(task.id),
            status = task.status.name,
            reviewedAt = requireNotNull(task.lastReplayedAt),
            reviewedBy = requireNotNull(task.lastReplayedBy),
        )
        return builder.ok().data(rs).build()
    }
}
