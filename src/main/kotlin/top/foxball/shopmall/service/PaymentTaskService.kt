package top.foxball.shopmall.service

import org.springframework.data.domain.Page
import top.foxball.shopmall.entity.jdbc.OutboxEvent

interface PaymentTaskService {
    fun list(adminId: Long, page: Int, size: Int, status: OutboxEvent.Status?, orderId: Long? = null): Page<OutboxEvent>

    fun summary(adminId: Long): PaymentTaskSummary

    fun retry(adminId: Long, taskId: Long, reason: String): OutboxEvent

    fun resolveInventoryReview(adminId: Long, taskId: Long, reason: String): OutboxEvent
}

/** failed 为需要人工重放的 DEAD 与 NEEDS_REPLAY 总数，pending 仅统计 PENDING。 */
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

    val orderEventTypes: Set<String> = setOf(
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
            (event.aggregateType == "PAYMENT" && event.eventType == "STRIPE_WEBHOOK")
}
