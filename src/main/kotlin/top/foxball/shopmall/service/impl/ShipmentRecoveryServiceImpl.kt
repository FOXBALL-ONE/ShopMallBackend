package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OrderEntity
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
        val task = latestTask(
            requireNotNull(shipment.id),
            eligibleType?.let(::listOf) ?: ALL_TASK_TYPES,
        )
        return status(
            task,
            task?.let { eligibleType == it.eventType && isRetryableStatus(it.status) } == true,
        )
    }

    @Transactional
    override fun retry(adminId: Long, shipmentNo: String, reason: String): ShipmentRecoveryStatus {
        adminAccessService.requireAdmin(adminId)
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

        val replayedAt = LocalDateTime.ofInstant(clock.instant(), clock.zone)
        replayAuditRepository.save(
            PaymentTaskReplayAudit(
                taskId = requireNotNull(task.id),
                operatorId = adminId,
                reason = reason.trim(),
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
        return status(task, false)
    }

    private fun eligibleTaskType(shipment: Shipment, order: OrderEntity): String? = when {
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
        order.status in setOf(top.foxball.shopmall.entity.jdbc.OrderStatus.PAID, top.foxball.shopmall.entity.jdbc.OrderStatus.SHIPPED) &&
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

    private fun status(task: OutboxEvent?, retryable: Boolean): ShipmentRecoveryStatus =
        task?.let {
            ShipmentRecoveryStatus(
                retryable = retryable,
                taskStatus = it.status,
                lastErrorCode = publicErrorCode(it.lastErrorCode),
                taskType = it.eventType,
            )
        } ?: ShipmentRecoveryStatus(
            retryable = false,
            taskStatus = null,
            lastErrorCode = null,
            taskType = null,
        )

    private fun publicErrorCode(errorCode: String?): String? = when {
        errorCode == null -> null
        errorCode.startsWith(ShipmentOutboxMarkers.SENT_PREFIX) ||
            errorCode.startsWith(ShipmentOutboxMarkers.LEASE_PREFIX) -> null
        errorCode.startsWith(ShipmentOutboxMarkers.RETRY_PREFIX) -> {
            val secondColon = errorCode.indexOf(':', ShipmentOutboxMarkers.RETRY_PREFIX.length)
            errorCode.takeIf { secondColon >= 0 }
                ?.substring(secondColon + 1)
                ?.takeIf(String::isNotBlank)
        }
        else -> errorCode
    }

    private fun isSystemCancellation(reason: String?): Boolean = reason in SYSTEM_CANCELLATION_REASONS

    private fun isRetryableStatus(status: OutboxEvent.Status): Boolean = status in FAILED_TASK_STATUSES

    private companion object {
        const val SHIPMENT_AGGREGATE = "SHIPMENT"
        const val LABEL_TASK = "SHIPMENT_LABEL_REQUESTED"
        const val CANCEL_TASK = "SHIPMENT_CANCEL_REQUESTED"
        const val MAX_REASON_LENGTH = 200
        val ALL_TASK_TYPES = listOf(LABEL_TASK, CANCEL_TASK)
        val FAILED_TASK_STATUSES = setOf(OutboxEvent.Status.DEAD, OutboxEvent.Status.NEEDS_REPLAY)
        val SYSTEM_CANCELLATION_REASONS = setOf(
            PaymentInventoryService.REFUND_CANCEL_REASON,
            STRIPE_CHARGEBACK_LOST,
            LABEL_FUNDING_HOLD_CANCEL_REASON,
        )
        const val LABEL_FUNDING_HOLD_CANCEL_REASON = "REMOTE_LABEL_FUNDING_HOLD"
    }
}
