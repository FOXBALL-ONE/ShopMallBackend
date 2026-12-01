package top.foxball.shopmall.service.impl

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.UserStatusException
import top.foxball.shopmall.handler.UserAlreadyExistsException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminUserDetails
import top.foxball.shopmall.service.AdminUserQuery
import top.foxball.shopmall.service.AdminUserService
import top.foxball.shopmall.service.BatchUpdateAdminUsersCommand
import top.foxball.shopmall.service.CreateAdminUserCommand
import top.foxball.shopmall.service.SupportAccountChange
import top.foxball.shopmall.service.SupportRoleAuthorizationService
import top.foxball.shopmall.service.SupportRoleAuthorizationStore
import top.foxball.shopmall.service.SupportRoleOperation
import top.foxball.shopmall.service.UpdateAdminUserCommand
import top.foxball.shopmall.service.UserService

@Service
class AdminUserServiceImpl(
    private val userRepository: UserRepository,
    private val userService: UserService,
    private val adminAccessService: AdminAccessService,
    private val supportRoles: SupportRoleAuthorizationStore,
    private val supportAuthorization: SupportRoleAuthorizationService,
) : AdminUserService {
    override fun list(adminId: Long, query: AdminUserQuery): Page<User> {
        adminAccessService.requireAdmin(adminId)
        val keyword = query.keyword?.trim()?.takeIf(String::isNotEmpty).orEmpty()
        return userRepository.findAllForAdmin(
            keyword = keyword,
            role = query.role,
            status = query.status,
            enabled = query.enabled,
            pageable = PageRequest.of(query.page.coerceAtLeast(0), query.size.coerceIn(1, 100)),
        )
    }

    @Transactional
    override fun get(adminId: Long, userId: Long): AdminUserDetails? {
        if (!supportRoles.databaseEnabled) {
            adminAccessService.requireAdmin(adminId)
            val user = userRepository.findById(userId).orElse(null) ?: return null
            return AdminUserDetails(user = user, activeTicketCount = supportRoles.countActiveTickets(userId))
        }
        val user = supportAuthorization.lockAdminAndUsers(adminId, listOf(userId))[userId] ?: return null
        return AdminUserDetails(
            user = user,
            authVersion = checkNotNull(supportRoles.currentVersion(userId)) { "用户认证版本不能为空" },
            activeTicketCount = supportRoles.countActiveTickets(userId),
            lastSupportRoleChange = supportRoles.lastRoleChange(userId),
        )
    }

    override fun changeSupportRole(
        adminId: Long,
        userId: Long,
        enabled: Boolean,
        expectedAuthVersion: Long,
        reason: String?,
    ): SupportAccountChange = supportAuthorization.change(
        adminId, userId, if (enabled) SupportRoleOperation.GRANT else SupportRoleOperation.REVOKE, expectedAuthVersion, reason,
    )

    override fun changeSupportAvailability(
        adminId: Long,
        userId: Long,
        enabled: Boolean,
        expectedAuthVersion: Long,
    ): SupportAccountChange = supportAuthorization.change(
        adminId, userId, if (enabled) SupportRoleOperation.RESTORE else SupportRoleOperation.DISABLE, expectedAuthVersion,
    )

    @Transactional
    override fun create(adminId: Long, command: CreateAdminUserCommand): User {
        requireAdminForWrite(adminId, emptyList())
        if (command.role == Role.SUPPORT) {
            throw ParamErrorException("请先创建普通顾客，再通过客服授权接口授予客服角色")
        }
        val email = normalizeAccountEmail(command.email)
        val username = command.username.trim()
        requireLoginCompatibleUsername(username)
        ensureUnique(email, username)
        if (command.status == Status.DELETED) {
            throw ParamErrorException("新建用户不能直接使用 DELETED（已删除）状态，请先创建后再执行逻辑删除")
        }
        ensureStatusAllowsLogin(command.status, command.enabled)
        return userService.createUser(
            User(
                email = email,
                username = username,
                password = command.password,
                firstName = command.firstName.trim(),
                lastName = command.lastName.trim(),
                phone = command.phone?.trim()?.takeIf(String::isNotEmpty),
                avatar = command.avatar?.trim()?.takeIf(String::isNotEmpty),
                locale = command.locale?.trim()?.takeIf(String::isNotEmpty),
                currency = command.currency?.trim()?.uppercase()?.takeIf(String::isNotEmpty),
                birthday = command.birthday,
                emailVerified = command.emailVerified,
                marketingConsent = command.marketingConsent,
                role = command.role,
                enabled = command.enabled,
                status = command.status,
            ),
        )
    }

    @Transactional
    override fun update(adminId: Long, userId: Long, command: UpdateAdminUserCommand): User? {
        requireAdminForWrite(adminId, listOf(userId))
        val email = normalizeAccountEmail(command.email)
        val username = command.username.trim()
        return userService.updateUsers(listOf(userId)) { user ->
            validateUpdate(adminId, user, command.role, command.enabled, command.status)
            val nextUsername = if ('@' in user.username && username == user.username.trim()) user.username else username
            if (nextUsername != user.username) requireLoginCompatibleUsername(nextUsername)
            ensureUnique(email, nextUsername, userId)
            user.email = email
            user.username = nextUsername
            user.firstName = command.firstName.trim()
            user.lastName = command.lastName.trim()
            user.phone = command.phone?.trim()?.takeIf(String::isNotEmpty)
            user.avatar = command.avatar?.trim()?.takeIf(String::isNotEmpty)
            user.locale = command.locale?.trim()?.takeIf(String::isNotEmpty)
            user.currency = command.currency?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            user.birthday = command.birthday
            user.emailVerified = command.emailVerified
            user.marketingConsent = command.marketingConsent
            user.role = command.role
            user.enabled = command.enabled
            user.status = command.status
        }?.single()?.also {
            try {
                userRepository.flush()
            } catch (ex: DataIntegrityViolationException) {
                throw (ex.accountIdentityConflict() ?: ex)
            }
        }
    }

    @Transactional
    override fun updatePassword(adminId: Long, userId: Long, newPassword: String): Boolean {
        requireAdminForWrite(adminId, listOf(userId))
        return userService.updatePassword(userId, newPassword)
    }

    @Transactional
    override fun updateBatch(
        adminId: Long,
        userIds: List<Long>,
        command: BatchUpdateAdminUsersCommand,
    ): List<User>? {
        val distinctIds = userIds.distinct()
        requireAdminForWrite(adminId, distinctIds)
        if (
            command.role == null && command.enabled == null && command.status == null &&
            command.emailVerified == null && command.marketingConsent == null
        ) {
            throw ParamErrorException("至少提供一个批量更新字段")
        }
        return userService.updateUsers(distinctIds) { user ->
            val nextRole = command.role ?: user.role
            val nextStatus = command.status ?: user.status
            val nextEnabled = command.enabled ?: user.enabled
            validateUpdate(adminId, user, nextRole, nextEnabled, nextStatus)
            user.role = nextRole
            user.status = nextStatus
            user.enabled = nextEnabled
            command.emailVerified?.let { user.emailVerified = it }
            command.marketingConsent?.let { user.marketingConsent = it }
        }
    }

    @Transactional
    override fun delete(adminId: Long, userId: Long): Long? {
        requireAdminForWrite(adminId, listOf(userId))
        if (adminId == userId) throw ForbiddenException("不能删除当前登录的管理员")
        return userId.takeIf(userService::deleteUserById)
    }

    @Transactional
    override fun deleteBatch(adminId: Long, userIds: List<Long>): List<Long>? {
        val distinctIds = userIds.distinct()
        requireAdminForWrite(adminId, distinctIds)
        if (adminId in distinctIds) throw ForbiddenException("不能删除当前登录的管理员")
        if (!userService.deleteUsersByIds(distinctIds)) return null
        return distinctIds
    }

    @Transactional
    override fun purge(adminId: Long, userId: Long): Long? {
        requireAdminForWrite(adminId, listOf(userId))
        if (adminId == userId) throw ForbiddenException("不能删除当前登录的管理员")
        return userId.takeIf(userService::purgeUserById)
    }

    @Transactional
    override fun purgeBatch(adminId: Long, userIds: List<Long>): List<Long>? {
        val distinctIds = userIds.distinct()
        requireAdminForWrite(adminId, distinctIds)
        if (adminId in distinctIds) throw ForbiddenException("不能删除当前登录的管理员")
        if (!userService.purgeUsersByIds(distinctIds)) return null
        return distinctIds
    }

    private fun ensureUnique(email: String, username: String, userId: Long? = null) {
        val usernameExists = if (userId == null) {
            userRepository.existsByUsername(username)
        } else {
            userRepository.existsByUsernameAndIdNot(username, userId)
        }
        if (usernameExists) throw UserAlreadyExistsException("用户名已存在")
        val emailExists = if (userId == null) {
            userRepository.existsByNormalizedEmail(email)
        } else {
            userRepository.existsOtherByNormalizedEmail(email, userId)
        }
        if (emailExists) throw UserAlreadyExistsException("邮箱已存在")
    }

    private fun requireLoginCompatibleUsername(username: String) {
        if ('@' in username) throw ParamErrorException("用户名不能包含 @")
    }

    private fun ensureStatusAllowsLogin(status: Status, enabled: Boolean) {
        if (enabled && status != Status.ACTIVE) {
            throw ParamErrorException(
                if (status == Status.DELETED) "已删除用户不能处于启用状态" else "停用用户不能处于启用状态",
            )
        }
    }

    private fun requireAdminForWrite(adminId: Long, userIds: Collection<Long>) {
        if (supportRoles.databaseEnabled) supportAuthorization.lockAdminAndUsers(adminId, userIds)
        else adminAccessService.requireAdmin(adminId)
    }

    private fun validateUpdate(adminId: Long, user: User, role: Role, enabled: Boolean, status: Status) {
        if (adminId == user.id && (role != Role.ADMIN || !enabled || status != Status.ACTIVE)) {
            throw ForbiddenException("不能禁用、删除或降级当前登录的管理员")
        }
        if (user.role == Role.SUPPORT && role == user.role && enabled == user.enabled && status == user.status) return
        if (status == Status.DELETED && user.status != Status.DELETED) {
            throw UserStatusException("不能通过通用更新接口直接设置 DELETED（已删除）状态，请先执行逻辑删除操作")
        }
        ensureStatusAllowsLogin(status, enabled)
    }
}
