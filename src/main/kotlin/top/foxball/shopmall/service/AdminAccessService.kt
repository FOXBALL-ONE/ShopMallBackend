package top.foxball.shopmall.service

import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import top.foxball.shopmall.authentication.JwtService
import top.foxball.shopmall.authentication.TokenType
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.shared.RefreshTokenStore
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** 根据持久化账号和明确配置判定后台及客户权限。 */
@Service
class AdminAccessService(
    private val userRepository: UserRepository,
    @Value("\${SUPPORT_STAFF_ACCOUNTS:}") configuredSupportAccounts: String = "",
    private val authorizationStore: SupportRoleAuthorizationStore? = null,
    private val refreshTokenStore: RefreshTokenStore? = null,
) {
    internal val databaseEnabled: Boolean = authorizationStore?.databaseEnabled == true

    internal val supportAccounts: Map<Long, UUID> = buildMap {
        require(!databaseEnabled || configuredSupportAccounts.isBlank()) {
            "shopmall.support.role-source=database 要求清空 SUPPORT_STAFF_ACCOUNTS"
        }
        if (configuredSupportAccounts.isNotBlank()) {
            for (entry in configuredSupportAccounts.split(',')) {
                val parts = entry.trim().split(':', limit = 2)
                val id = parts.first().toLongOrNull()
                require(id != null && id > 0 && parts.size == 2 && id !in this) {
                    "SUPPORT_STAFF_ACCOUNTS 必须由不重复的用户 ID:授权 UUID 组成"
                }
                val grant = runCatching { UUID.fromString(parts[1]) }.getOrNull()
                require(grant != null && grant.toString() == parts[1].lowercase()) {
                    "SUPPORT_STAFF_ACCOUNTS 的授权标识必须为标准 UUID"
                }
                put(id, grant)
            }
        }
    }

    /** 要求指定用户具有管理员角色，否则拒绝访问。 */
    fun requireAdmin(userId: Long) {
        if (!isAdmin(userId)) {
            throw ForbiddenException("仅管理员可以执行此操作")
        }
    }

    /** 在同一事务内按管理员串行化库存调整，并在获得锁后验证权限。 */
    fun requireAdminForUpdate(userId: Long) {
        val user = userRepository.findByIdForUpdate(userId)
        requireCurrentActorSession(userId, user)
        if (user?.let(::sessionRole) != "ADMIN") {
            throw ForbiddenException("仅管理员可以执行此操作")
        }
    }

    /** 要求指定用户为普通客户，避免管理员身份代替客户提交评价。 */
    fun requireCustomer(userId: Long) {
        if (userRepository.findById(userId).orElse(null)?.let(::sessionRole) != "CUSTOMER") {
            throw ForbiddenException("仅普通客户可以执行此操作")
        }
    }

    /**
     * 锁定并校验普通客户；供需要在用户维度串行化创建受限资源的写操作使用。
     *
     * 与 [requireCustomer] 保持相同的拒绝语义，仅查询方式改为悲观写锁。
     */
    fun requireCustomerForUpdate(userId: Long) {
        val user = userRepository.findByIdForUpdate(userId)
        requireCurrentActorSession(userId, user)
        if (user?.let(::sessionRole) != "CUSTOMER") {
            throw ForbiddenException("仅普通客户可以执行此操作")
        }
    }

    /** 在工单写事务中锁定顾客账号并重新核对发起请求的会话。 */
    fun requireCustomerForWrite(customerId: Long) {
        val user = userRepository.findByIdForUpdate(customerId) ?: throw TokenInvalidException()
        if (databaseEnabled || SecurityContextHolder.getContext().authentication != null) {
            requireCurrentSessionForUpdate(user)
        }
        if (sessionRole(user) != "CUSTOMER") {
            throw ForbiddenException("仅普通客户可以执行此操作")
        }
    }

    /** 判断指定用户是否是允许登录且状态正常的管理员。 */
    fun isAdmin(userId: Long): Boolean =
        userRepository.findById(userId).orElse(null)?.let(::sessionRole) == "ADMIN"

    /** 校验后台工单人员。写操作可在调用方事务内锁定账号。 */
    fun requireTicketStaff(userId: Long, forUpdate: Boolean = false): User {
        val user = if (forUpdate) userRepository.findByIdForUpdate(userId)
        else userRepository.findById(userId).orElse(null)
        requireCurrentActorSession(userId, user)
        return user?.takeIf { sessionRole(it) in TICKET_STAFF_ROLES }
            ?: throw ForbiddenException("仅启用的管理员或客服可以执行此操作")
    }

    fun isSupportStaff(user: User): Boolean = sessionRole(user) == "SUPPORT"

    /** 返回可分配的启用管理员及客服，按用户 ID 排序。 */
    fun listAssignableTicketStaff(): List<User> {
        val administrators = userRepository.findAllByEnabledTrueAndStatusAndRole(Status.ACTIVE, Role.ADMIN)
        val support = if (databaseEnabled) {
            userRepository.findAllByEnabledTrueAndStatusAndRole(Status.ACTIVE, Role.SUPPORT)
        } else {
            userRepository.findAllById(supportAccounts.keys)
        }
        return (administrators + support)
            .filter { sessionRole(it) in TICKET_STAFF_ROLES }
            .sortedBy { it.id }
    }

    fun sessionRole(user: User): String? = when {
        !user.enabled || user.status != Status.ACTIVE -> null
        databaseEnabled -> user.role.name
        user.role == Role.SUPPORT -> null
        user.id in supportAccounts -> if (user.role == Role.CUSTOMER) "SUPPORT" else null
        else -> user.role.name
    }

    fun supportGrant(user: User): UUID? = supportAccounts[user.id]

    internal fun isSupportAccount(user: User): Boolean = user.role == Role.SUPPORT || supportGrant(user) != null

    internal fun currentAuthorizationVersion(userId: Long): Long? =
        authorizationStore?.takeIf { databaseEnabled }?.currentVersion(userId)?.takeIf { it >= 0 }

    internal fun advanceAuthorizationVersion(userId: Long): Long =
        checkNotNull(authorizationStore).advanceVersion(userId)

    internal fun matchesSessionIdentity(user: User, claims: JwtService.Claims): Boolean {
        val role = claims.role ?: "CUSTOMER"
        if (claims.userId != user.id || role != sessionRole(user) || !canStartSession(role, claims.adminSession)) {
            return false
        }
        return if (databaseEnabled) {
            claims.role != null && claims.authVersion != null &&
                claims.authVersion == currentAuthorizationVersion(claims.userId)
        } else {
            claims.authVersion == null && claims.environmentAuthVersion == user.authVersion &&
                claims.supportGrant == supportGrant(user)
        }
    }

    /** 对已持有用户行锁的请求操作者复核过滤器认证时的访问令牌。 */
    fun requireCurrentSessionForUpdate(user: User) {
        val authentication = SecurityContextHolder.getContext().authentication ?: throw TokenInvalidException()
        val claims = authentication.details as? JwtService.Claims ?: throw TokenInvalidException()
        if (!authentication.isAuthenticated || authentication.principal != user.id || claims.type != TokenType.ACCESS ||
            !LocalDateTime.now(ZoneOffset.UTC).isBefore(claims.expiresAt) ||
            !matchesSessionIdentity(user, claims) ||
            (!databaseEnabled && claims.sessionVersion != refreshTokenStore?.sessionVersion(requireNotNull(user.id)))
        ) {
            throw TokenInvalidException()
        }
    }

    /** 区分请求操作者及分配工单时查询的候选账号。 */
    private fun requireCurrentActorSession(userId: Long, user: User?) {
        if (databaseEnabled && SecurityContextHolder.getContext().authentication?.principal == userId) {
            requireCurrentSessionForUpdate(user ?: throw TokenInvalidException())
        }
    }

    internal fun canStartSession(role: String, adminSession: Boolean): Boolean =
        if (adminSession) role in TICKET_STAFF_ROLES else role == "CUSTOMER" || role == "ADMIN"

    private companion object {
        val TICKET_STAFF_ROLES = setOf("ADMIN", "SUPPORT")
    }
}
