package top.foxball.shopmall.service.impl

import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.service.PaymentTaskSummary
import java.time.Clock
import java.time.LocalDateTime

@Service
class PaymentTaskServiceImpl(
    private val repository: OutboxEventRepository,
    private val auditRepository: PaymentTaskReplayAuditRepository,
    private val adminAccessService: AdminAccessService,
    private val clock: Clock,
) : PaymentTaskService {
    @Transactional(readOnly = true)
    override fun list(
        adminId: Long, page: Int, size: Int, status: OutboxEvent.Status?, orderId: Long?,
    ): Page<OutboxEvent> {
        adminAccessService.requireAdmin(adminId)
        require(page >= 0) { "page 必须大于或等于 0" }
        require(size in 1..100) { "size 必须在 1 到 100 之间" }
        require(orderId == null || orderId > 0) { "order_id 必须大于 0" }
        return repository.findPaymentTasks(
            PaymentTaskScope.orderEventTypes,
            status?.let(::setOf) ?: PaymentTaskScope.failedStatuses,
            PageRequest.of(page, size),
            orderId,
        )
    }

    @Transactional(readOnly = true)
    override fun summary(adminId: Long): PaymentTaskSummary {
        adminAccessService.requireAdmin(adminId)
        val counts = repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)
            .associate { it.status to it.count }
        val needsReplay = counts[OutboxEvent.Status.NEEDS_REPLAY] ?: 0
        val dead = counts[OutboxEvent.Status.DEAD] ?: 0
        return PaymentTaskSummary(
            pending = counts[OutboxEvent.Status.PENDING] ?: 0,
            failed = needsReplay + dead,
            needsReplay = needsReplay,
            dead = dead,
            inventoryReview = repository.countByAggregateTypeAndEventTypeAndStatusIn(
                "ORDER", PaymentInventoryReview.EVENT_TYPE, PaymentTaskScope.failedStatuses,
            ),
        )
    }

    @Transactional
    override fun retry(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        val event = lockTask(adminId, taskId, reason)
        when (event.eventType) {
            PaymentInventoryReview.EVENT_TYPE -> throw BusinessException(HttpStatus.CONFLICT, "库存差异需核对后人工结案")
            PaymentTaskScope.DISPUTE_EVENT_TYPE -> throw BusinessException(HttpStatus.CONFLICT, "争议请在 Stripe 后台处理")
        }
        if (event.status !in PaymentTaskScope.failedStatuses) {
            // 已恢复的任务允许重复提交，保留当前状态及首次重放信息，尤其不能把 SENT 重置为 PENDING。
            if (event.lastReplayedAt != null && event.lastReplayedBy != null) return event
            throw BusinessException(HttpStatus.CONFLICT, "仅 DEAD 或 NEEDS_REPLAY 状态的支付任务可以重试")
        }

        val now = clock.instant()
        recordOperatorAction(event, adminId, reason, LocalDateTime.ofInstant(now, clock.zone))
        event.status = OutboxEvent.Status.PENDING
        event.attempts = 0
        event.nextAttemptAt = now
        event.lastErrorCode = null
        return event
    }

    @Transactional
    override fun resolveInventoryReview(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        val event = lockTask(adminId, taskId, reason)
        if (event.eventType != PaymentInventoryReview.EVENT_TYPE) {
            throw BusinessException(HttpStatus.CONFLICT, "仅库存差异任务可以人工结案")
        }
        if (PaymentInventoryReview.isResolved(event)) return event
        if (event.status !in PaymentTaskScope.failedStatuses) {
            throw BusinessException(HttpStatus.CONFLICT, "仅 DEAD 或 NEEDS_REPLAY 状态的库存差异任务可以结案")
        }

        val now = clock.instant()
        recordOperatorAction(event, adminId, reason, LocalDateTime.ofInstant(now, clock.zone))
        event.status = OutboxEvent.Status.ACKNOWLEDGED
        event.acknowledgedAt = now
        event.nextAttemptAt = null
        event.lastErrorCode = null
        return event
    }

    private fun lockTask(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        adminAccessService.requireAdmin(adminId)
        require(taskId > 0) { "task_id 必须大于 0" }
        require(reason.isNotBlank() && reason.length in 1..200) { "reason 必须为 1 到 200 个字符且不能全为空白" }
        return repository.lockById(taskId)
            ?.takeIf(PaymentTaskScope::includes)
            ?: throw ResourceNotFoundException("支付任务不存在")
    }

    private fun recordOperatorAction(event: OutboxEvent, adminId: Long, reason: String, actedAt: LocalDateTime) {
        auditRepository.save(
            PaymentTaskReplayAudit(
                taskId = requireNotNull(event.id),
                operatorId = adminId,
                reason = reason.trim(),
                previousStatus = event.status,
                previousAttempts = event.attempts,
                replayedAt = actedAt,
            ),
        )
        event.lastReplayedAt = actedAt
        event.lastReplayedBy = adminId
    }
}
