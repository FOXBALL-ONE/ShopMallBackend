package top.foxball.shopmall.service

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.handler.SupportRoleException
import top.foxball.shopmall.handler.UserNotFoundException
import java.time.LocalDateTime

internal data class SupportAccountState(val role: Role, val enabled: Boolean, val status: Status) {
    val canSignIn: Boolean get() = enabled && status == Status.ACTIVE
}

internal enum class SupportRoleOperation { GRANT, REVOKE, DISABLE, RESTORE }

internal data class SupportRoleAudit(
    val actorId: Long,
    val userId: Long,
    val operation: SupportRoleOperation,
    val previous: SupportAccountState,
    val next: SupportAccountState,
    val authVersion: Long,
    val changedAt: LocalDateTime,
    val reason: String?,
    val releasedTicketCount: Int,
)

@Component
class SupportRoleAuthorizationStore(
    private val jdbc: JdbcTemplate,
    @Value("\${shopmall.support.role-source:environment}") roleSource: String,
) : ApplicationRunner {
    private val namedJdbc = NamedParameterJdbcTemplate(jdbc)

    val databaseEnabled: Boolean = when (roleSource.trim()) {
        "environment" -> false
        "database" -> true
        else -> error("shopmall.support.role-source 必须是 environment 或 database")
    }

    fun currentVersion(userId: Long): Long? =
        if (databaseEnabled) {
            jdbc.queryForList("select auth_version from users where id = ?", Long::class.javaObjectType, userId)
                .singleOrNull()
        } else {
            null
        }

    @Transactional
    fun advanceVersion(userId: Long): Long {
        if (!databaseEnabled) {
            throw SupportRoleException(
                SupportRoleException.Error.SUPPORT_ROLE_SOURCE_DISABLED,
                "当前采用环境名单授权，数据库客服角色管理未启用",
            )
        }
        if (jdbc.update("update users set auth_version = auth_version + 1 where id = ?", userId) != 1) {
            throw UserNotFoundException()
        }
        return checkNotNull(currentVersion(userId)) { "用户认证版本不能为空" }
    }

    internal fun countActiveTickets(userId: Long): Long =
        jdbc.queryForObject(
            "select count(*) from support_tickets where handled_by = ? and status in ('OPEN', 'IN_PROGRESS', 'RESOLVED')",
            Long::class.javaObjectType,
            userId,
        ) ?: 0L

    internal fun releaseActiveTickets(userId: Long): Int {
        // 调用方持有目标用户锁，新的指派需要取得同一个用户锁。先按 ID 锁定工单后再更新。
        val activeAssignment = "handled_by = ? and status in ('OPEN', 'IN_PROGRESS', 'RESOLVED')"
        jdbc.queryForList(
            "select id from support_tickets where $activeAssignment order by id for update",
            Long::class.javaObjectType,
            userId,
        )
        return jdbc.update(
            "update support_tickets set handled_by = null, version = version + 1 where $activeAssignment",
            userId,
        )
    }

    internal fun lastRoleChange(userId: Long): LastSupportRoleChange? =
        jdbc.query(
            """
            select actor_id, previous_role, role, changed_at, reason, released_ticket_count
            from support_role_audit
            where user_id = ? and operation in ('GRANT', 'REVOKE')
            order by auth_version desc
            limit 1
            """.trimIndent(),
            { rs, _ ->
                LastSupportRoleChange(
                    actorId = rs.getLong("actor_id"),
                    previousRole = Role.valueOf(rs.getString("previous_role")),
                    role = Role.valueOf(rs.getString("role")),
                    changedAt = rs.getObject("changed_at", LocalDateTime::class.java),
                    reason = rs.getString("reason"),
                    releasedTicketCount = rs.getInt("released_ticket_count"),
                )
            },
            userId,
        ).singleOrNull()

    internal fun record(change: SupportRoleAudit) {
        jdbc.update(
            """
            insert into support_role_audit (
                actor_id, user_id, operation, previous_role, role, previous_enabled, enabled,
                previous_status, status, auth_version, changed_at, reason, released_ticket_count
            ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            change.actorId,
            change.userId,
            change.operation.name,
            change.previous.role.name,
            change.next.role.name,
            change.previous.enabled,
            change.next.enabled,
            change.previous.status.name,
            change.next.status.name,
            change.authVersion,
            change.changedAt,
            change.reason,
            change.releasedTicketCount,
        )
    }

    internal fun hasSupportHistory(userIds: Collection<Long>): Boolean {
        val auditCheck = if (databaseEnabled) {
            " or exists (select 1 from support_role_audit where user_id in (:ids) or actor_id in (:ids))"
        } else {
            ""
        }
        return namedJdbc.queryForObject(
            """
            select case when
                exists (select 1 from support_tickets where handled_by in (:ids))
                or exists (select 1 from support_ticket_messages where sender_type = 'ADMIN' and sender_id in (:ids))
                or exists (
                    select 1 from support_ticket_message_attachments a join file_metadata f on f.id = a.file_id
                    join support_ticket_messages m on m.id = a.message_id
                    where m.sender_type = 'ADMIN' and f.owner_id in (:ids)
                )
                $auditCheck
            then true else false end
            """.trimIndent(),
            mapOf("ids" to userIds),
            Boolean::class.javaObjectType,
        ) == true
    }

    override fun run(args: ApplicationArguments) = validateSchema()

    /** 用只读查询验证数据库角色模式所需的字段已部署。 */
    fun validateSchema() {
        if (!databaseEnabled) return
        try {
            jdbc.queryForList("select auth_version from users where 1 = 0")
            jdbc.queryForList(
                """
                select actor_id, user_id, operation, previous_role, role, previous_enabled, enabled,
                       previous_status, status, auth_version, changed_at, reason, released_ticket_count
                from support_role_audit where 1 = 0
                """.trimIndent(),
            )
            jdbc.queryForList("select id, handled_by, version, status from support_tickets where 1 = 0")
            jdbc.queryForList("select id, sender_id, sender_type from support_ticket_messages where 1 = 0")
            jdbc.queryForList(
                "select a.message_id, f.owner_id from support_ticket_message_attachments a join file_metadata f on f.id = a.file_id where 1 = 0",
            )
        } catch (ex: DataAccessException) {
            throw IllegalStateException("数据库客服角色模式所需的用户、审计或工单字段不可用", ex)
        }
    }
}
