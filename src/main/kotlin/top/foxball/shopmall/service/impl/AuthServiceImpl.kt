package top.foxball.shopmall.service.impl

import java.time.LocalDateTime
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.handler.UserDisabledException
import top.foxball.shopmall.handler.UsernameOrPasswordErrorException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AuthService
import top.foxball.shopmall.service.MailService

/** 实现登录凭据校验、最近登录信息记录和密码变更后的会话撤销。 */
@Service
class AuthServiceImpl(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val loginTokenAuthentication: LoginTokenAuthentication,
    private val mailService: MailService,
    private val adminAccess: AdminAccessService,
) : AuthService {

    @Transactional
    override fun login(
        identifier: String,
        password: String,
        userAgent: String,
        clientIp: String,
        adminSession: Boolean,
    ): LoginTokenAuthentication.LoginResult {
        // 含 @ 视为邮箱登录，否则按用户名登录
        val isEmail = identifier.contains('@')
        // 标识不存在与密码错误统一回相同消息，避免账号枚举
        val user = if (isEmail) {
            val email = normalizeAccountEmail(identifier)
            val candidateId = userRepository.findUnambiguousEmailOwner(email)
                ?: throw UsernameOrPasswordErrorException()
            userRepository.findByIdForUpdate(candidateId)?.takeIf { normalizeAccountEmail(it.email) == email }
        } else {
            userRepository.findByUsernameForUpdate(identifier)
        } ?: throw UsernameOrPasswordErrorException()
        // 邮箱登录要求邮箱已验证；未验证同样回统一消息，避免泄露"邮箱已注册但未验证"
        if (isEmail && !user.emailVerified) throw UsernameOrPasswordErrorException()
        // 先校验密码再判账号是否禁用：错误密码一律回统一消息，避免「密码错误仍暴露账号已禁用」的枚举（见 QA S2 #3）
        if (!passwordEncoder.matches(password, user.password)) {
            throw UsernameOrPasswordErrorException()
        }
        if (!user.enabled || user.status != Status.ACTIVE) throw UserDisabledException()
        val role = adminAccess.sessionRole(user) ?: throw UsernameOrPasswordErrorException()
        if (!adminAccess.canStartSession(role, adminSession)) throw UsernameOrPasswordErrorException()
        // 登录成功：先落库最近登录时间/IP，再签发令牌，避免签发后落库失败产生孤立令牌
        user.lastLoginAt = LocalDateTime.now()
        user.lastLoginIp = clientIp
        userRepository.saveAndFlush(user)
        return loginTokenAuthentication.login(user, userAgent, adminSession)
    }

    @Transactional
    override fun changePassword(
        userId: Long,
        currentPassword: String,
        newPassword: String,
        verificationCode: String,
        userAgent: String,
    ) {
        val user = userRepository.findByIdForUpdate(userId)
            ?: throw UsernameOrPasswordErrorException()
        adminAccess.requireCurrentSessionForUpdate(user)
        // 先校验验证码：未通过即拒绝，避免后续密码比对成为"密码是否正确"的探测口
        mailService.verifyCode(user.email, verificationCode, userAgent, userId) {
            if (!passwordEncoder.matches(currentPassword, user.password)) {
                throw UsernameOrPasswordErrorException()
            }
            if (!user.enabled || user.status != Status.ACTIVE) throw UserDisabledException()
        }

        user.password = requireNotNull(passwordEncoder.encode(newPassword)) { "密码编码失败" }
        if (adminAccess.databaseEnabled) {
            userRepository.saveAndFlush(user)
            adminAccess.advanceAuthorizationVersion(userId)
        } else {
            user.authVersion = Math.incrementExact(user.authVersion)
            userRepository.save(user)
        }
    }
}
