package top.foxball.shopmall.service

import org.springframework.data.domain.Page
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit

interface PaymentTaskService {
    fun list(
        adminId: Long, page: Int, size: Int, status: OutboxEvent.Status?,
        orderId: Long? = null, taskId: Long? = null,
    ): Page<OutboxEvent>

    fun mailReviewHistory(adminId: Long, taskId: Long, page: Int, size: Int): Page<PaymentTaskReplayAudit>

    fun summary(adminId: Long): PaymentTaskSummary

    fun retry(adminId: Long, taskId: Long, reason: String): OutboxEvent

    fun resolveInventoryReview(adminId: Long, taskId: Long, reason: String): OutboxEvent

    fun reviewMail(
        adminId: Long,
        taskId: Long,
        outcome: MailReviewOutcome,
        reviewVersion: String,
        verified: Boolean,
        reason: String,
    ): OutboxEvent
}

/** failed 为待人工处理与停止重试的总数，pending 仅统计 PENDING。 */
data class PaymentTaskSummary(
    val pending: Long,
    val failed: Long,
    val needsReplay: Long,
    val dead: Long,
    val inventoryReview: Long = 0,
)

/** 列表、汇总、重放与监控共用同一业务范围。Webhook 的 aggregateId 可以为 0。 */
object PaymentTaskScope {
    const val DISPUTE_EVENT_TYPE = "PAYMENT_DISPUTE"
    const val MISSING_INVENTORY_RESOLUTION = "(e.lastReplayedAt is null or e.lastReplayedBy is null)"
    const val LEGACY_INVENTORY_ACK = "(e.aggregateType = 'ORDER' and e.eventType = '" +
        PaymentInventoryReview.EVENT_TYPE + "' and e.status = 'ACKNOWLEDGED' and " + MISSING_INVENTORY_RESOLUTION + ")"

    val orderEventTypes: Set<String> = setOf(
        "PAID",
        "PAYMENT_CANCEL_OR_REFUND",
        "PAYMENT_CONFLICT_REFUND",
        "PAYMENT_REFUND_REQUESTED",
        PaymentInventoryReview.EVENT_TYPE,
        DISPUTE_EVENT_TYPE,
        "REFUND_CONFIRMED",
        "REFUND_REQUESTED_NOTICE",
        "PAYMENT_RECONCILE",
    )
    val failedStatuses: Set<OutboxEvent.Status> = setOf(
        OutboxEvent.Status.DEAD,
        OutboxEvent.Status.NEEDS_REPLAY,
    )

    fun includes(event: OutboxEvent): Boolean =
        (event.aggregateType == "ORDER" && event.eventType in orderEventTypes) ||
            (event.aggregateType == "PAYMENT" && event.eventType == "STRIPE_WEBHOOK") ||
            (event.aggregateType == "SHIPMENT" && event.eventType == "SHIPMENT_DISPATCHED" &&
                (OutboxMailReview.uncertain(event.lastErrorCode) || OutboxMailReview.isResolved(event)))

    fun displayStatus(event: OutboxEvent): OutboxEvent.Status =
        if (event.aggregateType == "ORDER" && event.eventType == PaymentInventoryReview.EVENT_TYPE &&
            event.status == OutboxEvent.Status.ACKNOWLEDGED && !PaymentInventoryReview.isResolved(event)
        ) OutboxEvent.Status.NEEDS_REPLAY else event.status

    fun canResolveInventoryReview(event: OutboxEvent): Boolean =
        event.aggregateType == "ORDER" && event.eventType == PaymentInventoryReview.EVENT_TYPE &&
            displayStatus(event) in failedStatuses
}
