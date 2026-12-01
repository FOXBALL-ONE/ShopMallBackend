package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Lob
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.DialectOverride
import org.hibernate.annotations.Formula
import org.hibernate.dialect.PostgreSQLDialect
import java.time.LocalDateTime

/** 公告管理操作的追加式审计记录。 */
@Entity
@Table(
    name = "announcement_audit_logs",
    indexes = [
        Index(name = "idx_announcement_audit_logs_announcement_created", columnList = "announcement_id,created_at"),
        Index(name = "idx_announcement_audit_logs_operator_created", columnList = "operator_id,created_at"),
    ],
)
class AnnouncementAuditLog(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "announcement_id", nullable = false, updatable = false)
    var announcementId: Long = 0,

    @Column(name = "operator_id", nullable = false, updatable = false)
    var operatorId: Long = 0,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    var action: Action = Action.CREATED,

    @Lob
    @Column(name = "before_snapshot")
    var beforeSnapshot: String? = null,

    @Lob
    @Column(name = "after_snapshot", nullable = false)
    var afterSnapshot: String = "",

    @Column(length = 255)
    var reason: String? = null,

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: LocalDateTime? = null,
) {
    // PostgreSQL stores @Lob strings as large-object OIDs. Decode their contents for this predicate.
    @Formula(
        """case
            when action = 'SYSTEM_PUBLISHED' then 1
            when regexp_like(cast(before_snapshot as varchar), '$PUBLISHED_STATUS')
              or regexp_like(cast(after_snapshot as varchar), '$PUBLISHED_STATUS') then 1
            when regexp_like(cast(before_snapshot as varchar), '$SCHEDULED_STATUS')
              or regexp_like(cast(after_snapshot as varchar), '$SCHEDULED_STATUS') then -1
            else 0 end""",
    )
    @DialectOverride.Formula(
        dialect = PostgreSQLDialect::class,
        override = Formula(
            """case
                when action = 'SYSTEM_PUBLISHED' then 1
                when convert_from(lo_get(before_snapshot), 'UTF8') ~ '$PUBLISHED_STATUS'
                  or convert_from(lo_get(after_snapshot), 'UTF8') ~ '$PUBLISHED_STATUS' then 1
                when convert_from(lo_get(before_snapshot), 'UTF8') ~ '$SCHEDULED_STATUS'
                  or convert_from(lo_get(after_snapshot), 'UTF8') ~ '$SCHEDULED_STATUS' then -1
                else 0 end""",
        ),
    )
    val publicationEvidence: Int = 0

    fun effectiveAction(): Action =
        if (action == Action.ARCHIVED && (reason == DELETE_REASON || reason == BATCH_DELETE_REASON)) {
            Action.DELETED
        } else {
            action
        }

    enum class Action {
        CREATED,
        UPDATED,
        PUBLISHED,
        SYSTEM_PUBLISHED,
        SYSTEM_EXPIRED,
        OFFLINE,
        ARCHIVED,
        DELETED,
        COPIED,
    }

    companion object {
        const val DELETE_REASON = "管理员删除公告"
        const val BATCH_DELETE_REASON = "管理员批量删除公告"
        const val ACTUAL_PUBLICATION = 1
        const val SCHEDULED_WITHOUT_PUBLICATION = -1
        private const val PUBLISHED_STATUS = "\"status\"\\s*:\\s*\"PUBLISHED\""
        private const val SCHEDULED_STATUS = "\"status\"\\s*:\\s*\"SCHEDULED\""
    }
}
