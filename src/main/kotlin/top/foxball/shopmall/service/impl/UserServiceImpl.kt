package top.foxball.shopmall.service.impl

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.SupportRoleException
import top.foxball.shopmall.handler.SupportRoleException.Error.SUPPORT_ACCOUNT_STATE_CONFLICT
import top.foxball.shopmall.handler.UserAlreadyExistsException
import top.foxball.shopmall.handler.UserStatusException
import top.foxball.shopmall.repository.AnnouncementUserStateRepository
import top.foxball.shopmall.repository.LogisticsIdempotencyRepository
import top.foxball.shopmall.repository.OrderIdempotencyRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.repository.SupportTicketMessageAttachmentRepository
import top.foxball.shopmall.repository.SupportTicketMessageRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.CustomerReviewService
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.SupportAccountState
import top.foxball.shopmall.service.SupportRoleAuthorizationStore
import top.foxball.shopmall.service.UserService
import java.time.LocalDateTime
import java.util.UUID

/** 用户资料与配送地址的业务实现，负责所有权校验、新用户密码加密和账户状态变化后的会话撤销。 */
@Service
@Transactional(readOnly = true)
class UserServiceImpl(
    private val userRepository: UserRepository,
    private val loginTokenAuthentication: LoginTokenAuthentication,
    private val passwordEncoder: PasswordEncoder,
    private val shoppingCartRepository: ShoppingCartRepository,
    private val orderRepository: OrderRepository,
    private val logisticsIdempotencyRepository: LogisticsIdempotencyRepository,
    private val orderIdempotencyRepository: OrderIdempotencyRepository,
    private val customerReviewService: CustomerReviewService,
    private val announcementUserStateRepository: AnnouncementUserStateRepository,
    private val supportTicketRepository: SupportTicketRepository,
    private val supportTicketMessageRepository: SupportTicketMessageRepository,
    private val supportTicketMessageAttachmentRepository: SupportTicketMessageAttachmentRepository,
    private val fileService: FileService,
    private val supportRoles: SupportRoleAuthorizationStore,
    private val adminAccess: AdminAccessService,
) : UserService {

    @Transactional
    override fun createUser(user: User): User {
        if (user.role == Role.SUPPORT) {
            throw ParamErrorException("请先创建普通顾客，再通过客服授权接口授予客服角色")
        }
        user.email = normalizeAccountEmail(user.email)
        requireAvailableRegistrationIdentity(user.username, user.email)
        user.avatar = user.avatar?.trim()?.takeIf(String::isNotEmpty)
        user.avatar?.let { fileService.lockManagedImageReferences(listOf(it)) }
        user.password = requireNotNull(passwordEncoder.encode(user.password)) { "密码编码失败" }
        return try {
            userRepository.saveAndFlush(user)
        } catch (ex: DataIntegrityViolationException) {
            throw (ex.accountIdentityConflict() ?: ex)
        }
    }

    override fun requireAvailableRegistrationIdentity(username: String, email: String) {
        if (userRepository.existsByUsername(username)) throw UserAlreadyExistsException("用户名已存在")
        if (userRepository.existsByNormalizedEmail(normalizeAccountEmail(email))) {
            throw UserAlreadyExistsException("邮箱已存在")
        }
    }

    override fun getUserById(id: Long): User? = userRepository.findWithDeliveryAddressById(id)

    override fun getUserByUsername(username: String): User? = userRepository.findByUsername(username)

    override fun getUsernameById(id: Long): String? = userRepository.findById(id).orElse(null)?.username

    override fun getUsernamesByIds(ids: List<Long>): Map<Long, String> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            userRepository.findAllById(ids).associate { requireNotNull(it.id) to it.username }
        }

    override fun getUsersByIds(ids: List<Long>): List<User> =
        usersWithDeliveryAddressInRequestedOrder(ids)

    @Transactional
    override fun updateProfile(userId: Long, change: (User) -> Unit): User? {
        return updateUsers(listOf(userId)) { user ->
            adminAccess.requireCurrentSessionForUpdate(user)
            if (supportRoles.databaseEnabled && user.role == Role.SUPPORT) {
                throw ForbiddenException("平台客服不能更新顾客资料")
            }
            change(user)
        }?.single()
    }

    @Transactional
    override fun updateUsers(userIds: List<Long>, change: (User) -> Unit): List<User>? {
        val distinctIds = userIds.distinct()
        if (distinctIds.isEmpty()) return emptyList()
        val users = lockedUsersInRequestedOrder(distinctIds)
        if (users.size != distinctIds.size) return null
        val newAvatarUrls = mutableSetOf<String>()
        val changedSecurityIds = users.mapNotNull { user ->
            val previous = SupportAccountState(user.role, user.enabled, user.status)
            val previousPassword = user.password
            val previousEmail = user.email
            val previousUsername = user.username
            val previousAvatar = user.avatar
            val wasEmailVerified = user.emailVerified
            change(user)
            if (user.avatar != previousAvatar) {
                user.avatar = user.avatar?.trim()?.takeIf(String::isNotEmpty)
                user.avatar?.takeIf { it != previousAvatar?.trim() }?.let(newAvatarUrls::add)
            }
            val next = SupportAccountState(user.role, user.enabled, user.status)
            if (previous != next && (previous.role == Role.SUPPORT || next.role == Role.SUPPORT)) {
                throw SupportRoleException(SUPPORT_ACCOUNT_STATE_CONFLICT, "请使用客服授权或客服登录状态接口变更账号")
            }
            val securityChanged = previous != next || previousEmail != user.email ||
                previousUsername != user.username || (wasEmailVerified && !user.emailVerified) ||
                previousPassword != user.password
            user.updatedAt = LocalDateTime.now()
            if (!supportRoles.databaseEnabled && securityChanged) {
                user.authVersion = Math.incrementExact(user.authVersion)
            }
            user.id.takeIf { securityChanged }
        }
        if (newAvatarUrls.isNotEmpty()) fileService.lockManagedImageReferences(newAvatarUrls)
        val savedUsers = userRepository.saveAll(users)
        if (supportRoles.databaseEnabled) changedSecurityIds.forEach { supportRoles.advanceVersion(it) }
        return savedUsers
    }

    @Transactional
    override fun updatePassword(userId: Long, newPassword: String): Boolean {
        val user = userRepository.findByIdForUpdate(userId) ?: return false
        requireCurrentOwnSession(user)
        user.password = requireNotNull(passwordEncoder.encode(newPassword)) { "密码编码失败" }
        user.updatedAt = LocalDateTime.now()
        if (!supportRoles.databaseEnabled) user.authVersion = Math.incrementExact(user.authVersion)
        userRepository.save(user)
        if (supportRoles.databaseEnabled) supportRoles.advanceVersion(userId)
        return true
    }

    override fun getDeliveryAddresses(userId: Long): List<DeliveryAddressItem>? =
        userRepository.findWithDeliveryAddressById(userId)?.deliveryAddress?.toList()

    override fun getDeliveryAddress(userId: Long, addressId: UUID): DeliveryAddressItem? =
        userRepository.findWithDeliveryAddressById(userId)?.let { user ->
            user.deliveryAddress.firstOrNull { it.id == addressId }
                ?: run {
                    requireAddressOwner(userId, addressId)
                    null
                }
        }

    @Transactional
    override fun createDeliveryAddress(userId: Long, address: DeliveryAddressItem): DeliveryAddressItem? {
        val user = userRepository.findByIdForUpdate(userId) ?: return null
        requireOwnAddressSession(user)
        if (user.deliveryAddress.size >= MAX_DELIVERY_ADDRESSES) {
            throw ParamErrorException("配送地址最多保存 $MAX_DELIVERY_ADDRESSES 个")
        }

        val savedAddress = address.copy(id = UUID.randomUUID())
        if (user.deliveryAddress.isEmpty() || savedAddress.isDefault) {
            user.deliveryAddress.forEach { it.isDefault = false }
            savedAddress.isDefault = true
        }
        user.deliveryAddress.add(savedAddress)
        return savedAddress
    }

    @Transactional
    override fun updateDeliveryAddress(
        userId: Long,
        addressId: UUID,
        address: DeliveryAddressItem,
    ): DeliveryAddressItem? {
        val user = userRepository.findByIdForUpdate(userId) ?: return null
        requireOwnAddressSession(user)
        val index = user.deliveryAddress.indexOfFirst { it.id == addressId }
        if (index < 0) {
            requireAddressOwner(userId, addressId)
            return null
        }

        val currentAddress = user.deliveryAddress[index]
        val hasAnotherDefault = user.deliveryAddress.any { it.id != addressId && it.isDefault }
        val savedAddress = address.copy(
            id = addressId,
            isDefault = address.isDefault || (currentAddress.isDefault && !hasAnotherDefault),
        )
        if (savedAddress.isDefault) {
            user.deliveryAddress.forEach { it.isDefault = false }
        }
        user.deliveryAddress[index] = savedAddress
        return savedAddress
    }

    @Transactional
    override fun saveDefaultDeliveryAddress(userId: Long, address: DeliveryAddressItem): DeliveryAddressItem? {
        val user = userRepository.findByIdForUpdate(userId) ?: return null
        requireOwnAddressSession(user)
        val savedAddress = user.deliveryAddress.firstOrNull {
            it.name == address.name &&
                it.phone == address.phone &&
                it.company == address.company &&
                it.country == address.country &&
                it.stateOrProvince == address.stateOrProvince &&
                it.city == address.city &&
                it.district == address.district &&
                it.postalCode == address.postalCode &&
                it.address1 == address.address1 &&
                it.address2 == address.address2 &&
                it.deliveryInstructions == address.deliveryInstructions
        } ?: run {
            if (user.deliveryAddress.size >= MAX_DELIVERY_ADDRESSES) {
                throw ParamErrorException("配送地址最多保存 $MAX_DELIVERY_ADDRESSES 个")
            }
            address.copy(id = UUID.randomUUID()).also(user.deliveryAddress::add)
        }
        user.deliveryAddress.forEach { it.isDefault = it.id == savedAddress.id }
        return savedAddress
    }

    @Transactional
    override fun deleteDeliveryAddress(userId: Long, addressId: UUID): Boolean? {
        val user = userRepository.findByIdForUpdate(userId) ?: return null
        requireOwnAddressSession(user)
        val index = user.deliveryAddress.indexOfFirst { it.id == addressId }
        if (index < 0) {
            requireAddressOwner(userId, addressId)
            return false
        }

        val addresses = user.deliveryAddress
        val wasDefault = addresses[index].isDefault
        if (index == addresses.lastIndex) {
            addresses.removeAt(index)
        } else {
            val retained = addresses.filterIndexed { position, _ -> position != index }
            // Hibernate associates list rows with sort_order. Reinsert shifted rows with their existing UUIDs.
            addresses.clear()
            userRepository.flush()
            addresses.addAll(retained)
        }
        if (wasDefault && addresses.isNotEmpty()) {
            addresses.first().isDefault = true
        }
        return true
    }

    @Transactional
    override fun deleteUserById(id: Long): Boolean {
        val user = userRepository.findByIdForUpdate(id) ?: return false
        val changed = markDeleted(user)
        if (!supportRoles.databaseEnabled && changed) user.authVersion = Math.incrementExact(user.authVersion)
        if (changed) userRepository.save(user)
        if (supportRoles.databaseEnabled && changed) supportRoles.advanceVersion(id)
        return true
    }

    /**
     * Deletes all requested users atomically. If any requested ID does not exist,
     * no user is deleted and the method returns false.
     */
    @Transactional
    override fun deleteUsersByIds(ids: List<Long>): Boolean {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return true

        val users = lockedUsersInRequestedOrder(distinctIds)
        if (users.size != distinctIds.size) return false

        val changed = users.filter(::markDeleted)
        if (!supportRoles.databaseEnabled) changed.forEach { it.authVersion = Math.incrementExact(it.authVersion) }
        userRepository.saveAll(changed)
        if (supportRoles.databaseEnabled) changed.forEach { supportRoles.advanceVersion(requireNotNull(it.id)) }
        return true
    }

    @Transactional
    override fun purgeUserById(id: Long): Boolean {
        val user = userRepository.findByIdForUpdate(id) ?: return false
        requireCurrentOwnSession(user)
        requireSupportRevoked(user)
        if (user.status != Status.DELETED) {
            throw UserStatusException("只有状态为 DELETED（已删除）的用户才能彻底删除")
        }
        deleteRelatedData(listOf(user))
        userRepository.delete(user)
        if (!supportRoles.databaseEnabled) loginTokenAuthentication.revokeAll(id)
        return true
    }

    @Transactional
    override fun purgeUsersByIds(ids: List<Long>): Boolean {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return true

        val users = lockedUsersInRequestedOrder(distinctIds)
        if (users.size != distinctIds.size) return false
        users.forEach {
            requireCurrentOwnSession(it)
            requireSupportRevoked(it)
        }
        if (users.any { it.status != Status.DELETED }) {
            throw UserStatusException("只有状态为 DELETED（已删除）的用户才能彻底删除")
        }

        deleteRelatedData(users)
        userRepository.deleteAll(users)
        if (!supportRoles.databaseEnabled) distinctIds.forEach(loginTokenAuthentication::revokeAll)
        return true
    }

    /**
     * 有任何历史订单的用户只能保留软删除状态，不能通过账户清理移除订单及资金记录。
     * 调用方已按稳定顺序锁住所有用户，与下单的用户行锁互斥；批量预检必须早于任何关联删除。
     */
    private fun deleteRelatedData(users: List<User>) {
        val userIds = users.map { requireNotNull(it.id) }
        if (orderRepository.findIdsByCustomerIdIn(userIds).isNotEmpty()) {
            throw UserStatusException("用户存在历史订单，只能保留已删除状态，不能彻底删除")
        }

        if (userIds.any { it in adminAccess.supportAccounts } || supportRoles.hasSupportHistory(userIds)) {
            throw UserStatusException("用户关联客服授权或工单处理历史，只能保留已删除状态")
        }

        val ticketIds = supportTicketRepository.findIdsByCustomerIdIn(userIds).distinct()
        if (ticketIds.isNotEmpty()) {
            val messageIds = supportTicketMessageRepository.findIdsByTicketIdIn(ticketIds).distinct()
            if (messageIds.isNotEmpty()) {
                supportTicketMessageAttachmentRepository.deleteAllByMessageIdIn(messageIds)
                supportTicketMessageRepository.deleteAllByIdIn(messageIds)
            }
            supportTicketRepository.deleteAllByIdIn(ticketIds)
        }

        logisticsIdempotencyRepository.deleteAllByActorIdIn(userIds)

        orderIdempotencyRepository.deleteAllByCustomerIdIn(userIds)
        customerReviewService.deleteAllByCustomers(userIds)
        announcementUserStateRepository.deleteAllByUserIdIn(userIds)
        shoppingCartRepository.deleteAllByCustomerIdIn(userIds)
        val usersWithAvatars = users.filter { it.avatar != null }
        if (usersWithAvatars.isNotEmpty()) {
            // Remove only the accounts' own references before checking whether their files are still in use.
            usersWithAvatars.forEach { it.avatar = null }
            userRepository.flush()
        }
        fileService.deleteAllByOwnerIds(userIds)
    }

    private fun lockedUsersInRequestedOrder(ids: List<Long>): List<User> {
        val usersById = userRepository.findAllByIdInForUpdate(ids).associateBy { it.id }
        return ids.mapNotNull(usersById::get)
    }

    private fun usersWithDeliveryAddressInRequestedOrder(ids: List<Long>): List<User> {
        if (ids.isEmpty()) return emptyList()

        val usersById = userRepository.findAllWithDeliveryAddressByIdIn(ids).associateBy { it.id }
        return ids.distinct().mapNotNull(usersById::get)
    }

    /** 地址只属于创建它的用户；不存在的地址仍由调用方按 404 处理。 */
    private fun requireAddressOwner(userId: Long, addressId: UUID) {
        if (userRepository.findUserIdsByDeliveryAddressId(addressId).any { it != userId }) {
            throw ForbiddenException("只能访问自己的配送地址")
        }
    }

    private fun markDeleted(user: User): Boolean {
        requireCurrentOwnSession(user)
        requireSupportRevoked(user)
        val changed = user.status != Status.DELETED || user.enabled
        user.status = Status.DELETED
        user.enabled = false
        return changed
    }

    private fun requireSupportRevoked(user: User) {
        if (user.role == Role.SUPPORT) {
            throw SupportRoleException(SUPPORT_ACCOUNT_STATE_CONFLICT, "请先撤销客服权限，再删除账号")
        }
    }

    private fun requireCurrentOwnSession(user: User) {
        if (SecurityContextHolder.getContext().authentication?.principal == user.id) {
            adminAccess.requireCurrentSessionForUpdate(user)
        }
    }

    private fun requireOwnAddressSession(user: User) {
        if (SecurityContextHolder.getContext().authentication != null) {
            adminAccess.requireCurrentSessionForUpdate(user)
        }
    }

    private companion object {
        const val MAX_DELIVERY_ADDRESSES = 20
    }
}
