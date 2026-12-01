package top.foxball.shopmall.service

import top.foxball.shopmall.entity.jdbc.OutboxEvent
import java.security.MessageDigest
import java.util.HexFormat

enum class MailReviewOutcome {
    DELIVERY_CONFIRMED,
    MANUALLY_NOTIFIED,
    CLOSED_WITHOUT_SENDING,
    REQUEUE_CONFIRMED_NOT_SENT;

    internal val auditMarker: String get() = "[$name]"
}

internal object OutboxMailReview {
    const val PREPARATION_PREFIX = "OUTBOX_MPRE:"
    const val ATTEMPT_PREFIX = "OUTBOX_MAIL:"
    const val UNCERTAIN_PREFIX = "OUTBOX_MAYBE:"
    const val UNCERTAIN_ERROR = "OUTBOX_MAIL_DELIVERY_UNCERTAIN"
    const val CLOSED_ERROR = "OUTBOX_MAIL_REVIEW_CLOSED"
    const val PREPARATION_ERROR = "MAIL_PRE"
    const val LEGACY_SEND_ERROR = "IllegalStateException"
    const val SHIPMENT_MAIL_QUERY = "e.aggregateType = 'SHIPMENT' and e.eventType = 'SHIPMENT_DISPATCHED'"
    const val UNCERTAIN_QUERY = "(locate('$UNCERTAIN_PREFIX', e.lastErrorCode) = 1" +
        " or e.lastErrorCode in ('$UNCERTAIN_ERROR', '$LEGACY_SEND_ERROR'))"
    const val SHIPMENT_TASK_QUERY = "($SHIPMENT_MAIL_QUERY and ($UNCERTAIN_QUERY or e.lastErrorCode = '$CLOSED_ERROR'))"

    // 现有审计表在理由中保存核查结论，普通重试理由保留为原文。
    fun auditOutcome(reason: String): MailReviewOutcome? =
        MailReviewOutcome.entries.firstOrNull { reason.startsWith("${it.auditMarker} ") }

    fun requirePlainRetryReason(reason: String) {
        val marker = MailReviewOutcome.entries.firstOrNull { reason.startsWith(it.auditMarker) }
        require(marker == null) { "普通重试原因不能以系统核查标记 ${marker?.auditMarker} 开头，请改用文字描述" }
    }

    fun isMail(aggregateType: String, eventType: String): Boolean = when (aggregateType) {
        "ORDER" -> eventType == "PAID" || isRefund(aggregateType, eventType)
        "SHIPMENT" -> eventType == "SHIPMENT_DISPATCHED"
        else -> false
    }

    fun isRefund(aggregateType: String, eventType: String): Boolean =
        aggregateType == "ORDER" && (eventType == "REFUND_REQUESTED_NOTICE" || eventType == "REFUND_CONFIRMED")

    fun uncertain(code: String?): Boolean = code == UNCERTAIN_ERROR ||
        code == LEGACY_SEND_ERROR || code?.startsWith(UNCERTAIN_PREFIX) == true

    fun attemptId(taskId: Long, recordId: String): String = "$taskId/$recordId"

    fun refundSnapshot(event: OutboxEvent): PaymentRefundNotice? {
        if (!isRefund(event.aggregateType, event.eventType)) return null
        return try {
            PaymentRefundNoticeCodec.decodeForDelivery(event.payload, event.aggregateId, event.eventType)
        } catch (_: InvalidRefundNoticeSnapshotException) {
            null
        }
    }

    fun replayBlockReason(event: OutboxEvent): String? {
        if (!isMail(event.aggregateType, event.eventType)) return null
        return PaymentRefundNoticeCodec.replayBlockReason(event) ?: if (uncertain(event.lastErrorCode)) {
            "邮件服务可能已接收本次通知。请核对发件记录和处理结果，再登记结案。"
        } else null
    }

    fun needsReview(event: OutboxEvent): Boolean =
        event.status in PaymentTaskScope.failedStatuses && replayBlockReason(event) != null

    fun isResolved(event: OutboxEvent): Boolean =
        event.status == OutboxEvent.Status.ACKNOWLEDGED && event.lastErrorCode == CLOSED_ERROR

    fun version(event: OutboxEvent): String {
        val state = "${event.id}|${event.status}|${event.attempts}|${event.lastErrorCode}|" +
            "${event.lastReplayedAt}|${event.lastReplayedBy}"
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(state.toByteArray()))
    }
}
