package top.foxball.shopmall.service

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.SupportRoleException
import top.foxball.shopmall.handler.SupportRoleException.Error
import top.foxball.shopmall.handler.UnauthorizedException
import top.foxball.shopmall.handler.UserNotFoundException
import top.foxball.shopmall.repository.UserRepository
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

@Service
class SupportRoleAuthorizationService(
    private val users: UserRepository,
    private val adminAccess: AdminAccessService,
    private val store: SupportRoleAuthorizationStore,
) {
    /** 调用方在事务内。数据库模式下，操作者和目标先按 ID 顺序取得同一组行锁。 */
    internal fun lockAdminAndUsers(adminId: Long, userIds: Collection<Long>): Map<Long, User> {
        val lockedUsers = users.findAllByIdInForUpdate((userIds + adminId).distinct().sorted())
            .associateBy { requireNotNull(it.id) }
        val admin = lockedUsers[adminId] ?: throw UnauthorizedException()
        adminAccess.requireCurrentSessionForUpdate(admin)
        if (adminAccess.sessionRole(admin) != "ADMIN") {
            throw ForbiddenException("仅管理员可以执行此操作")
        }
        return lockedUsers
    }

    @Transactional
    internal fun change(
        adminId: Long,
        userId: Long,
        operation: SupportRoleOperation,
        expectedAuthVersion: Long,
        reason: String? = null,
    ): SupportAccountChange {
        if (!store.databaseEnabled) {
            adminAccess.requireAdmin(adminId)
            throw SupportRoleException(Error.SUPPORT_ROLE_SOURCE_DISABLED, "当前采用环境名单授权，数据库客服角色管理未启用")
        }
        val user = lockAdminAndUsers(adminId, listOf(userId))[userId] ?: throw UserNotFoundException()
        if (expectedAuthVersion < 0) throw ParamErrorException("expected_auth_version 必须为非负整数")
        val version = checkNotNull(store.currentVersion(userId)) { "用户认证版本不能为空" }
        if (version != expectedAuthVersion) {
            throw SupportRoleException(Error.AUTH_VERSION_CONFLICT, "账号已被其他操作更新，请刷新后重试")
        }
        val normalizedReason = reason?.trim()?.takeIf(String::isNotEmpty)
        if (normalizedReason != null && normalizedReason.codePointCount(0, normalizedReason.length) > 200) {
            throw ParamErrorException("授权说明最多 200 个字符")
        }

        val previous = SupportAccountState(user.role, user.enabled, user.status)
        val next = when {
            previous.status == Status.DELETED -> throw SupportRoleException(
                Error.SUPPORT_ACCOUNT_STATE_CONFLICT,
                "已删除的账号不能变更客服权限或登录状态",
            )
            operation == SupportRoleOperation.GRANT && previous.canSignIn && previous.role != Role.ADMIN ->
                previous.copy(role = Role.SUPPORT)
            operation == SupportRoleOperation.REVOKE && previous.role != Role.ADMIN ->
                previous.copy(role = Role.CUSTOMER)
            operation == SupportRoleOperation.DISABLE && previous.role == Role.SUPPORT ->
                if (previous.canSignIn) previous.copy(enabled = false, status = Status.INACTIVE) else previous
            operation == SupportRoleOperation.RESTORE && previous.role == Role.SUPPORT ->
                previous.copy(enabled = true, status = Status.ACTIVE)
            else -> throw SupportRoleException(
                Error.SUPPORT_ACCOUNT_STATE_CONFLICT,
                when (operation) {
                    SupportRoleOperation.GRANT -> "仅启用且状态为正常的普通顾客可以授权为客服"
                    SupportRoleOperation.REVOKE -> "仅普通顾客或平台客服可以执行撤权操作"
                    SupportRoleOperation.DISABLE, SupportRoleOperation.RESTORE -> "仅平台客服可以变更客服登录状态"
                },
            )
        }
        if (next == previous) {
            return SupportAccountChange(userId, user.role, user.enabled, user.status, version, null, 0)
        }

        val changedAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
        user.role = next.role
        user.enabled = next.enabled
        user.status = next.status
        val newVersion = store.advanceVersion(userId)
        val releasedTicketCount = if (operation == SupportRoleOperation.REVOKE || operation == SupportRoleOperation.DISABLE) {
            store.releaseActiveTickets(userId)
        } else {
            0
        }
        store.record(
            SupportRoleAudit(
                adminId, userId, operation, previous, next, newVersion, changedAt, normalizedReason, releasedTicketCount,
            ),
        )
        return SupportAccountChange(userId, user.role, user.enabled, user.status, newVersion, changedAt, releasedTicketCount)
    }
}
