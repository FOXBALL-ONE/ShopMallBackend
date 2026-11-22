package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import java.time.LocalDateTime

/** 每次失败任务恢复的追加式审计；不保存负载和支付凭据。 */
@Entity
@Table(
    name = "payment_task_replay_audit",
    indexes = [Index(name = "idx_payment_task_replay_audit_task", columnList = "task_id,replayed_at")],
)
class PaymentTaskReplayAudit(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "task_id", nullable = false, updatable = false)
    var taskId: Long = 0,

    @Column(name = "operator_id", nullable = false, updatable = false)
    var operatorId: Long = 0,

    @Column(nullable = false, updatable = false, length = 200)
    var reason: String = "",

    @Enumerated(EnumType.STRING)
    @Column(name = "previous_status", nullable = false, updatable = false, length = 16)
    var previousStatus: OutboxEvent.Status = OutboxEvent.Status.DEAD,

    @Column(name = "previous_attempts", nullable = false, updatable = false)
    var previousAttempts: Int = 0,

    @Column(name = "replayed_at", nullable = false, updatable = false)
    var replayedAt: LocalDateTime = LocalDateTime.MIN,
)
