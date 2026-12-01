package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.handler.ShipmentNotFoundException
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.ShipmentRecoveryService
import top.foxball.shopmall.service.ShipmentRecoveryStatus
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import java.time.Clock
import java.time.LocalDateTime

@Service
class ShipmentRecoveryServiceImpl(
    private val shipmentRepository: ShipmentRepository,
    private val orderRepository: OrderRepository,
    private val outboxRepository: OutboxEventRepository,
    private val replayAuditRepository: PaymentTaskReplayAuditRepository,
    private val stripeWebhookEventRepository: StripeWebhookEventRepository,
    private val adminAccessService: AdminAccessService,
    private val clock: Clock,
) : ShipmentRecoveryService {

    @Transactional(readOnly = true)
    override fun get(adminId: Long, shipmentNo: String): ShipmentRecoveryStatus {
        adminAccessService.requireAdmin(adminId)
        val shipment = shipmentRepository.findByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        val order = orderRepository.findById(shipment.orderId).orElseThrow { ShipmentNotFoundException() }
        val eligibleType = eligibleTaskType(shipment, order)
        val shipmentId = requireNotNull(shipment.id)
        val task = latestTask(shipmentId, eligibleType?.let(::listOf) ?: ALL_TASK_TYPES)
        return status(
            shipmentId,
            task,
            task?.let { eligibleType == it.eventType && it.status in FAILED_TASK_STATUSES &&
                !OutboxMailReview.needsReview(it) } == true,
        )
    }

    @Transactional
    override fun retry(adminId: Long, shipmentNo: String, reason: String): ShipmentRecoveryStatus {
        adminAccessService.requireAdminForUpdate(adminId)
        require(reason.isNotBlank() && reason.length in 1..MAX_REASON_LENGTH) {
            "reason 必须为 1 到 200 个字符且不能全为空白"
        }

        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo)
            ?: throw ShipmentNotFoundException()
        val order = orderRepository.lockById(identity.orderId)
            ?: throw ShipmentNotFoundException()
        val shipment = shipmentRepository.findByIdForUpdate(identity.shipmentId)
            ?: throw ShipmentNotFoundException()
        val taskType = eligibleTaskType(shipment, order)
            ?: throw ShipmentStatusException("当前运单不可恢复异步任务")
        val candidate = latestTask(requireNotNull(shipment.id), listOf(taskType))
            ?: throw ShipmentStatusException("当前运单没有可恢复的异步任务")
        val task = outboxRepository.lockById(requireNotNull(candidate.id))
            ?: throw ShipmentStatusException("当前运单的异步任务已不存在")
        if (task.aggregateType != SHIPMENT_AGGREGATE ||
            task.aggregateId != requireNotNull(shipment.id) ||
            task.eventType != taskType
        ) {
            throw ShipmentStatusException("当前运单的异步任务已发生变化，请刷新后重试")
        }
        if (task.status !in FAILED_TASK_STATUSES) {
            throw ShipmentStatusException("仅 DEAD 或 NEEDS_REPLAY 状态的运单任务可以重试")
        }
        if (OutboxMailReview.needsReview(task)) {
            throw ShipmentStatusException("发货邮件需在支付任务页核对外部记录后处理")
        }
        val retryReason = reason.trim()
        if (task.eventType == DISPATCH_TASK) {
            OutboxMailReview.requirePlainRetryReason(retryReason)
        }

        val replayedAt = LocalDateTime.ofInstant(clock.instant(), clock.zone)
        replayAuditRepository.save(
            PaymentTaskReplayAudit(
                taskId = requireNotNull(task.id),
                operatorId = adminId,
                reason = retryReason,
                previousStatus = task.status,
                previousAttempts = task.attempts,
                replayedAt = replayedAt,
            ),
        )
        task.status = OutboxEvent.Status.PENDING
        task.attempts = 0
        task.nextAttemptAt = clock.instant()
        task.acknowledgedAt = null
        task.lastErrorCode = null
        task.lastReplayedAt = replayedAt
        task.lastReplayedBy = adminId
        return status(identity.shipmentId, task, false)
    }

    private fun eligibleTaskType(shipment: Shipment, order: OrderEntity): String? = when {
        shipment.status in DISPATCHED_STATUSES && order.status != OrderStatus.DELETED ->
            DISPATCH_TASK

        shipment.status == ShipmentStatus.LABEL_PENDING &&
            shipment.shippedAt == null && shipment.deliveredAt == null &&
            labelCreationIsEligible(order) -> LABEL_TASK

        shipment.status == ShipmentStatus.CANCEL_PENDING &&
            shipment.shippedAt == null && shipment.deliveredAt == null ->
            if (shipment.trackingNo != null || isSystemCancellation(shipment.cancelReason)) {
                CANCEL_TASK
            } else {
                LABEL_TASK
            }

        else -> null
    }

    private fun labelCreationIsEligible(order: OrderEntity): Boolean =
        order.status in setOf(OrderStatus.PAID, OrderStatus.SHIPPED) &&
            !order.hasShipmentRefundHold() &&
            !order.hasFullShipmentChargeback() &&
            !hasUnresolvedShipmentDispute(order, stripeWebhookEventRepository, outboxRepository)

    private fun latestTask(shipmentId: Long, taskTypes: Collection<String>): OutboxEvent? =
        taskTypes.mapNotNull { taskType ->
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                SHIPMENT_AGGREGATE,
                shipmentId,
                taskType,
            )
        }.maxByOrNull { it.id ?: Long.MIN_VALUE }

    private fun status(shipmentId: Long, task: OutboxEvent?, retryable: Boolean): ShipmentRecoveryStatus =
        ShipmentRecoveryStatus(
            retryable = retryable,
            taskStatus = task?.status,
            lastErrorCode = if (task != null && OutboxMailReview.needsReview(task)) OutboxMailReview.UNCERTAIN_ERROR
                else OutboxDeliveryMarkers.publicErrorCode(task?.lastErrorCode),
            taskType = task?.eventType,
            mailReviewTaskIds = outboxRepository.findShipmentMailReviewTaskIds(shipmentId, FAILED_TASK_STATUSES),
        )

    private fun isSystemCancellation(reason: String?): Boolean = reason in SYSTEM_CANCELLATION_REASONS

    private companion object {
        const val SHIPMENT_AGGREGATE = "SHIPMENT"
        const val LABEL_TASK = "SHIPMENT_LABEL_REQUESTED"
        const val CANCEL_TASK = "SHIPMENT_CANCEL_REQUESTED"
        const val DISPATCH_TASK = "SHIPMENT_DISPATCHED"
        const val MAX_REASON_LENGTH = 200
        val ALL_TASK_TYPES = listOf(LABEL_TASK, CANCEL_TASK, DISPATCH_TASK)
        val DISPATCHED_STATUSES = setOf(
            ShipmentStatus.IN_TRANSIT,
            ShipmentStatus.OUT_FOR_DELIVERY,
            ShipmentStatus.DELIVERED,
        )
        val FAILED_TASK_STATUSES = setOf(OutboxEvent.Status.DEAD, OutboxEvent.Status.NEEDS_REPLAY)
        val SYSTEM_CANCELLATION_REASONS = setOf(
            PaymentInventoryService.REFUND_CANCEL_REASON,
            STRIPE_CHARGEBACK_LOST,
            LABEL_FUNDING_HOLD_CANCEL_REASON,
        )
        const val LABEL_FUNDING_HOLD_CANCEL_REASON = "REMOTE_LABEL_FUNDING_HOLD"
    }
}
