package top.foxball.shopmall.service

import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import java.util.UUID

/** 用户与配送地址服务，统一处理用户资料的批量操作和地址归属关系。 */
interface UserService {

    /** 创建单个用户；明文密码会被加密后持久化。 */
    fun createUser(user: User): User

    fun requireAvailableRegistrationIdentity(username: String, email: String)

    /** 按主键查询用户；不存在时返回 `null`。 */
    fun getUserById(id: Long): User?

    /** 按用户名精确查询用户；不存在时返回 `null`。 */
    fun getUserByUsername(username: String): User?

    /** 按主键查询用户名；不存在时返回 `null`。 */
    fun getUsernameById(id: Long): String?

    /** 批量查询用户名，以用户主键为键，不加载配送地址。 */
    fun getUsernamesByIds(ids: List<Long>): Map<Long, String>

    /** 按主键集合查询用户，不保证包含所有传入主键。 */
    fun getUsersByIds(ids: List<Long>): List<User>

    /** 在账号行锁内更新发起请求的用户资料。 */
    fun updateProfile(userId: Long, change: (User) -> Unit): User?

    /** 在行锁内更新指定账号；任意账号不存在时整批不写。 */
    fun updateUsers(userIds: List<Long>, change: (User) -> Unit): List<User>?

    /** 修改指定用户的密码并撤销其全部登录会话；用户不存在时返回 `false`。 */
    fun updatePassword(userId: Long, newPassword: String): Boolean

    /** 查询用户的全部配送地址；用户不存在时返回 `null`。 */
    fun getDeliveryAddresses(userId: Long): List<DeliveryAddressItem>?

    /** 查询用户拥有的指定配送地址；用户或地址不存在时返回 `null`。 */
    fun getDeliveryAddress(userId: Long, addressId: UUID): DeliveryAddressItem?

    /** 为指定用户新增配送地址；用户不存在时返回 `null`。 */
    fun createDeliveryAddress(userId: Long, address: DeliveryAddressItem): DeliveryAddressItem?

    /** 更新用户拥有的配送地址；用户或地址不存在时返回 `null`。 */
    fun updateDeliveryAddress(userId: Long, addressId: UUID, address: DeliveryAddressItem): DeliveryAddressItem?

    /** 将地址设为默认配送地址；相同地址不存在时先保存，用户不存在时返回 `null`。 */
    fun saveDefaultDeliveryAddress(userId: Long, address: DeliveryAddressItem): DeliveryAddressItem?

    /** 删除用户拥有的配送地址；用户不存在时返回 `null`。 */
    fun deleteDeliveryAddress(userId: Long, addressId: UUID): Boolean?

    /** 逻辑删除单个用户并撤销其会话；用户不存在时返回 `false`。 */
    fun deleteUserById(id: Long): Boolean

    /** 批量逻辑删除用户并撤销相关会话。 */
    fun deleteUsersByIds(ids: List<Long>): Boolean

    /** 物理删除单个已逻辑删除用户及其关联数据；用户不存在时返回 `false`。 */
    fun purgeUserById(id: Long): Boolean

    /** 批量物理删除已逻辑删除用户及其关联数据。 */
    fun purgeUsersByIds(ids: List<Long>): Boolean
}
