package top.foxball.shopmall.service.impl

import jakarta.persistence.EntityManager
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PAYMENT_TASK_QUERY_SCOPE
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.MailReviewOutcome
import top.foxball.shopmall.service.OutboxMailReview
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
    private val entityManager: EntityManager,
) : PaymentTaskService {
    @Transactional(readOnly = true)
    override fun list(
        adminId: Long, page: Int, size: Int, status: OutboxEvent.Status?, orderId: Long?, taskId: Long?,
    ): Page<OutboxEvent> {
        adminAccessService.requireAdmin(adminId)
        require(page >= 0) { "page 必须大于或等于 0" }
        require(size in 1..100) { "size 必须在 1 到 100 之间" }
        require(orderId == null || orderId > 0) { "order_id 必须大于 0" }
        require(taskId == null || taskId > 0) { "task_id 必须大于 0" }
        val statuses = status?.let(::setOf)
            ?: if (taskId == null) PaymentTaskScope.failedStatuses else OutboxEvent.Status.entries.toSet()
        val pageable = PageRequest.of(page, size)
        if (OutboxEvent.Status.NEEDS_REPLAY !in statuses && status != OutboxEvent.Status.ACKNOWLEDGED) {
            return repository.findPaymentTasks(PaymentTaskScope.orderEventTypes, statuses, pageable, orderId, taskId)
        }

        val legacy = "(${PaymentTaskScope.LEGACY_INVENTORY_ACK} or ${PaymentTaskScope.LEGACY_ALIPAY_REJECTION_ACK})"
        // 管理端将只有投递确认的库存核查归入待人工处理，数据库中的投递状态继续保留。
        val statusFilter = if (status == OutboxEvent.Status.ACKNOWLEDGED) {
            "e.status in :statuses and not $legacy"
        } else {
            "(e.status in :statuses or $legacy)"
        }
        val from = "from OutboxEvent e where $PAYMENT_TASK_QUERY_SCOPE and $statusFilter " +
            "and (:taskId is null or e.id = :taskId) " +
            "and (:orderId is null or (e.aggregateType = 'ORDER' and e.aggregateId = :orderId) " +
            "or (e.aggregateType = 'SHIPMENT' and exists " +
            "(select 1 from Shipment s where s.id = e.aggregateId and s.orderId = :orderId)))"
        val items = entityManager.createQuery("select e $from order by e.createdAt desc, e.id desc", OutboxEvent::class.java)
            .setParameter("orderEventTypes", PaymentTaskScope.orderEventTypes)
            .setParameter("statuses", statuses)
            .setParameter("orderId", orderId)
            .setParameter("taskId", taskId)
            .setFirstResult(pageable.offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .setMaxResults(size)
            .resultList
        val total = entityManager.createQuery("select count(e) $from", Long::class.javaObjectType)
            .setParameter("orderEventTypes", PaymentTaskScope.orderEventTypes)
            .setParameter("statuses", statuses)
            .setParameter("orderId", orderId)
            .setParameter("taskId", taskId)
            .singleResult
        return PageImpl(items, pageable, total)
    }

    @Transactional(readOnly = true)
    override fun mailReviewHistory(adminId: Long, taskId: Long, page: Int, size: Int): Page<PaymentTaskReplayAudit> {
        adminAccessService.requireAdmin(adminId)
        require(taskId > 0) { "task_id 必须大于 0" }
        require(page >= 0) { "page 必须大于或等于 0" }
        require(size in 1..100) { "size 必须在 1 到 100 之间" }
        val task = repository.findById(taskId).orElse(null)
            ?: throw ResourceNotFoundException("支付任务不存在")
        if (!PaymentTaskScope.includes(task) || !OutboxMailReview.isMail(task.aggregateType, task.eventType)) {
            throw ResourceNotFoundException("邮件支付任务不存在")
        }
        return auditRepository.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(page, size))
    }

    @Transactional(readOnly = true)
    override fun summary(adminId: Long): PaymentTaskSummary {
        adminAccessService.requireAdmin(adminId)
        val counts = repository.summarizePaymentTasks(PaymentTaskScope.orderEventTypes)
            .associate { it.status to it.count }
        val legacyInventoryReviews = entityManager.createQuery(
            "select count(e) from OutboxEvent e where ${PaymentTaskScope.LEGACY_INVENTORY_ACK}",
            Long::class.javaObjectType,
        ).singleResult
        val legacyAlipayRejections = entityManager.createQuery(
            "select count(e) from OutboxEvent e where ${PaymentTaskScope.LEGACY_ALIPAY_REJECTION_ACK}",
            Long::class.javaObjectType,
        ).singleResult
        val needsReplay = (counts[OutboxEvent.Status.NEEDS_REPLAY] ?: 0) + legacyInventoryReviews + legacyAlipayRejections
        val dead = counts[OutboxEvent.Status.DEAD] ?: 0
        return PaymentTaskSummary(
            pending = counts[OutboxEvent.Status.PENDING] ?: 0,
            failed = needsReplay + dead,
            needsReplay = needsReplay,
            dead = dead,
            inventoryReview = repository.countByAggregateTypeAndEventTypeAndStatusIn(
                "ORDER", PaymentInventoryReview.EVENT_TYPE, PaymentTaskScope.failedStatuses,
            ) + legacyInventoryReviews,
        )
    }

    @Transactional
    override fun retry(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        val event = lockTask(adminId, taskId, reason)
        when (event.eventType) {
            PaymentInventoryReview.EVENT_TYPE -> throw BusinessException(HttpStatus.CONFLICT, "库存差异需核对后人工结案")
            PaymentTaskScope.DISPUTE_EVENT_TYPE -> throw BusinessException(HttpStatus.CONFLICT, "争议请在 Stripe 后台处理")
            PaymentTaskScope.ALIPAY_REFUND_REJECTED -> throw BusinessException(HttpStatus.CONFLICT, "支付宝已明确拒绝退款，请走资金核查处置")
        }
        if (OutboxMailReview.isResolved(event)) {
            throw BusinessException(HttpStatus.CONFLICT, "邮件通知已人工结案")
        }
        OutboxMailReview.replayBlockReason(event)?.let { throw BusinessException(HttpStatus.CONFLICT, it) }
        if (event.status !in PaymentTaskScope.failedStatuses) {
            // 已恢复的任务允许重复提交，保留当前状态及首次重放信息，尤其不能把 SENT 重置为 PENDING。
            if (event.lastReplayedAt != null && event.lastReplayedBy != null) return event
            throw BusinessException(HttpStatus.CONFLICT, "仅 DEAD 或 NEEDS_REPLAY 状态的支付任务可以重试")
        }
        val retryReason = reason.trim()
        if (OutboxMailReview.isMail(event.aggregateType, event.eventType)) {
            OutboxMailReview.requirePlainRetryReason(retryReason)
        }
        val now = clock.instant()
        recordOperatorAction(event, adminId, retryReason, LocalDateTime.ofInstant(now, clock.zone))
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
        if (!PaymentTaskScope.canResolveInventoryReview(event)) {
            throw BusinessException(HttpStatus.CONFLICT, "仅待库存核查的任务可以结案")
        }

        val now = clock.instant()
        recordOperatorAction(event, adminId, reason, LocalDateTime.ofInstant(now, clock.zone))
        if (event.status != OutboxEvent.Status.ACKNOWLEDGED || event.acknowledgedAt == null) {
            event.acknowledgedAt = now
        }
        event.status = OutboxEvent.Status.ACKNOWLEDGED
        event.nextAttemptAt = null
        event.lastErrorCode = null
        return event
    }

    @Transactional
    override fun reviewMail(
        adminId: Long,
        taskId: Long,
        outcome: MailReviewOutcome,
        reviewVersion: String,
        verified: Boolean,
        reason: String,
    ): OutboxEvent {
        val event = lockTask(adminId, taskId, reason)
        require(reason.length <= 160) { "reason 必须为 1 到 160 个字符且不能全为空白" }
        require(verified) { "请确认已核对外部记录及本次处理结论" }
        if (!OutboxMailReview.needsReview(event) || reviewVersion != OutboxMailReview.version(event)) {
            throw BusinessException(HttpStatus.CONFLICT, "邮件任务已变化，请刷新后重新核查")
        }
        if (outcome == MailReviewOutcome.REQUEUE_CONFIRMED_NOT_SENT &&
            OutboxMailReview.refundSnapshot(event) == null
        ) {
            throw BusinessException(HttpStatus.CONFLICT, "仅具备完整退款快照的通知可在核实未发送后重新排队")
        }

        val now = clock.instant()
        recordOperatorAction(event, adminId, "${outcome.auditMarker} ${reason.trim()}", LocalDateTime.ofInstant(now, clock.zone))
        if (outcome == MailReviewOutcome.REQUEUE_CONFIRMED_NOT_SENT) {
            event.status = OutboxEvent.Status.PENDING
            event.attempts = 0
            event.nextAttemptAt = now
            event.acknowledgedAt = null
            event.lastErrorCode = null
        } else {
            event.status = OutboxEvent.Status.ACKNOWLEDGED
            event.acknowledgedAt = now
            event.nextAttemptAt = null
            event.lastErrorCode = OutboxMailReview.CLOSED_ERROR
        }
        return event
    }

    private fun lockTask(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        // 用户锁先于任务锁，并持有到任务和审计一起提交。
        adminAccessService.requireAdminForUpdate(adminId)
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
