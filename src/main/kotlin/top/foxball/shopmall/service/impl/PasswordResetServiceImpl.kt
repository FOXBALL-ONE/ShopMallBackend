package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.PasswordResetProperties
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.EmailSendFailedException
import top.foxball.shopmall.handler.PasswordResetTokenInvalidException
import top.foxball.shopmall.handler.PasswordResetUnavailableException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.PasswordResetService
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64

@Service
class PasswordResetServiceImpl(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val mailSender: JavaMailSender,
    private val redis: StringRedisTemplate,
    private val properties: PasswordResetProperties,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
    private val adminAccess: AdminAccessService,
    transactionManager: PlatformTransactionManager,
) : PasswordResetService {

    private val transactions = TransactionTemplate(transactionManager)
    private val emailTemplate = ClassPathResource("templates/mail/password-reset.html")
        .inputStream
        .bufferedReader(StandardCharsets.UTF_8)
        .use { it.readText() }

    override fun requestReset(email: String) {
        val normalizedEmail = normalizeAccountEmail(email)
        val userId = userRepository.findUnambiguousEmailOwner(normalizedEmail) ?: return
        // Read the version before the account snapshot so later account changes invalidate the ticket.
        val version = if (adminAccess.databaseEnabled) adminAccess.currentAuthorizationVersion(userId) ?: return else null
        val user = userRepository.findById(userId).orElse(null) ?: return
        if (normalizeAccountEmail(user.email) != normalizedEmail || !canReset(user)) return
        val tokenOwner = if (version != null) "$userId:$version" else environmentTokenOwner(user)
        val lockKey = "$KEY_PREFIX_LOCK$userId"
        val acquired = redis.opsForValue().setIfAbsent(
            lockKey,
            "1",
            Duration.ofSeconds(properties.sendIntervalSeconds),
        ) == true
        if (!acquired) return

        val tokenBytes = ByteArray(TOKEN_BYTES).also(secureRandom::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val tokenDigest = digest(token)
        val tokenKey = "$KEY_PREFIX_TOKEN$tokenDigest"
        val userKey = "$KEY_PREFIX_USER$userId"
        val ttlMillis = Duration.ofSeconds(properties.ttlSeconds).toMillis().toString()
        val issueKeys = mutableListOf(userKey, tokenKey)
        redis.opsForValue().get(userKey)?.let { previousDigest ->
            issueKeys += "$KEY_PREFIX_TOKEN$previousDigest"
        }

        try {
            redis.execute(issueScript, issueKeys, tokenDigest, tokenOwner, ttlMillis)
            sendMail(user.email, token)
        } catch (ex: Exception) {
            redis.execute(cleanupScript, listOf(userKey, tokenKey), tokenDigest)
            redis.delete(lockKey)
            if (ex is EmailSendFailedException) throw ex
            log.error("Failed to issue password reset link for user {}", userId, ex)
            throw EmailSendFailedException("密码重置邮件发送失败，请稍后重试")
        }
    }

    override fun resetPassword(token: String, newPassword: String) {
        val normalizedToken = token.trim()
        if (normalizedToken.isEmpty()) throw PasswordResetTokenInvalidException()

        val tokenDigest = digest(normalizedToken)
        val tokenKey = "$KEY_PREFIX_TOKEN$tokenDigest"
        try {
            val tokenOwner = redis.opsForValue().get(tokenKey) ?: throw PasswordResetTokenInvalidException()
            val userId = tokenOwner.substringBefore(':').toLongOrNull() ?: throw PasswordResetTokenInvalidException()
            transactions.executeWithoutResult {
                val user = userRepository.findByIdForUpdate(userId) ?: throw PasswordResetTokenInvalidException()
                if (!canReset(user)) throw PasswordResetTokenInvalidException()
                val expectedOwner = if (adminAccess.databaseEnabled) {
                    val version = adminAccess.currentAuthorizationVersion(userId) ?: throw PasswordResetTokenInvalidException()
                    "$userId:$version"
                } else environmentTokenOwner(user)
                val originalOwner = if (!adminAccess.databaseEnabled && tokenOwner == userId.toString()) {
                    tokenOwner
                } else expectedOwner
                if (tokenOwner != originalOwner) throw PasswordResetTokenInvalidException()

                val userKey = "$KEY_PREFIX_USER$userId"
                val valid = redis.execute(
                    validateScript, listOf(tokenKey, userKey), tokenDigest, expectedOwner, originalOwner,
                )
                if (valid != 1L) throw PasswordResetTokenInvalidException()

                val newHash = requireNotNull(passwordEncoder.encode(newPassword)) { "密码编码失败" }
                check(newHash != user.password) { "密码编码未生成新的哈希" }
                user.password = newHash
                if (!adminAccess.databaseEnabled) user.authVersion = Math.incrementExact(user.authVersion)
                userRepository.saveAndFlush(user)
                if (adminAccess.databaseEnabled) adminAccess.advanceAuthorizationVersion(userId)

                // The committed account state invalidates the link and all old sessions. Redis keys can expire
                // naturally if cleanup fails. Never rotate the Redis session version after new logins can start.
                TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                    override fun afterCommit() {
                        try {
                            redis.execute(cleanupScript, listOf(userKey, tokenKey), tokenDigest)
                        } catch (ex: RuntimeException) {
                            log.warn(
                                "event=password_reset_cache_cleanup_failed user_id={} error_type={}",
                                userId, ex.javaClass.simpleName,
                            )
                        }
                    }
                })
            }
        } catch (ex: DataAccessException) {
            log.warn("Password reset storage operation failed ({})", ex.javaClass.simpleName)
            throw PasswordResetUnavailableException()
        } catch (ex: TransactionException) {
            log.warn("Password reset transaction failed ({})", ex.javaClass.simpleName)
            throw PasswordResetUnavailableException()
        }
    }

    private fun canReset(user: User): Boolean =
        !adminAccess.isSupportAccount(user) && adminAccess.sessionRole(user) in RESETTABLE_ROLES

    private fun environmentTokenOwner(user: User): String =
        "${requireNotNull(user.id)}:password:${digest("${normalizeAccountEmail(user.email)}\u0000${user.password}")}"

    private fun sendMail(to: String, token: String) {
        try {
            val resetUrl = properties.storefrontBaseUrl.toString().trimEnd('/') + "/reset-password#token=$token"
            val html = emailTemplate.replace("{{reset_url}}", resetUrl)
            val message = mailSender.createMimeMessage()
            MimeMessageHelper(message, true, "UTF-8").apply {
                setTo(to)
                setFrom(properties.from.ifBlank { mailUsername })
                setSubject("${properties.subjectPrefix} | Reset your password")
                setText(
                    "Use this link to reset your PELISSA password: $resetUrl " +
                        "The link expires in 5 minutes and can be used only once. " +
                        "If you did not request this, you can safely ignore this email.",
                    html,
                )
            }
            mailSender.send(message)
        } catch (ex: Exception) {
            throw EmailSendFailedException("密码重置邮件发送失败，请稍后重试")
        }
    }

    private fun digest(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val TOKEN_BYTES = 32
        const val KEY_PREFIX_TOKEN = "auth:password-reset:token:"
        const val KEY_PREFIX_USER = "auth:password-reset:user:"
        const val KEY_PREFIX_LOCK = "auth:password-reset:lock:"
        val RESETTABLE_ROLES = setOf("CUSTOMER", "ADMIN")
        val secureRandom = SecureRandom()
        val log = LoggerFactory.getLogger(PasswordResetServiceImpl::class.java)

        val issueScript = DefaultRedisScript<Long>().apply {
            setScriptText(
                """
                if KEYS[3] then
                    redis.call('DEL', KEYS[3])
                end
                redis.call('PSETEX', KEYS[2], ARGV[3], ARGV[2])
                redis.call('PSETEX', KEYS[1], ARGV[3], ARGV[1])
                return 1
                """.trimIndent(),
            )
            resultType = Long::class.java
        }

        val cleanupScript = DefaultRedisScript<Long>().apply {
            setScriptText(
                """
                if redis.call('GET', KEYS[1]) == ARGV[1] then
                    redis.call('DEL', KEYS[1])
                    redis.call('DEL', KEYS[2])
                    return 1
                end
                return 0
                """.trimIndent(),
            )
            resultType = Long::class.java
        }

        val validateScript = DefaultRedisScript<Long>().apply {
            setScriptText(
                """
                if redis.call('GET', KEYS[2]) ~= ARGV[1] then
                    return 0
                end
                local owner = redis.call('GET', KEYS[1])
                if owner ~= ARGV[2] then
                    if owner ~= ARGV[3] then
                        return 0
                    end
                    local ttl = redis.call('PTTL', KEYS[1])
                    if ttl <= 0 then
                        return 0
                    end
                    redis.call('PSETEX', KEYS[1], ttl, ARGV[2])
                end
                return 1
                """.trimIndent(),
            )
            resultType = Long::class.java
        }
    }
}
