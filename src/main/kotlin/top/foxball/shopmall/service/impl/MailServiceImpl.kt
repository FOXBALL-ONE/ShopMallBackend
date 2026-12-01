package top.foxball.shopmall.service.impl

import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import top.foxball.shopmall.config.MailProperties
import top.foxball.shopmall.handler.EmailSendFailedException
import top.foxball.shopmall.handler.VerificationCodeInvalidException
import top.foxball.shopmall.handler.VerificationCodeRateLimitException
import top.foxball.shopmall.service.MailService
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.UUID

/**
 * [MailService] 的实现：验证码记录、校验失败计数、发送间隔锁、每日计数与 IP 计数均经
 * [StringRedisTemplate] 以可读 key 存储（见 [top.foxball.shopmall.config.RedisTemplateConfig] 关于可读 key 的说明）。
 *
 * - 验证码记录：`mail:verification:code:{email}` → Redis Hash{code,ua,uid,issueId,reservation}，TTL = [MailProperties.ttlSeconds]
 * - 校验失败计数：`mail:verification:attempts:{email}`，首次失败起 TTL = [MailProperties.ttlSeconds]；
 *   签发新验证码或校验通过时清零，达 [MailProperties.maxAttempts] 后拒绝继续校验
 * - 发送间隔锁：`mail:verification:lock:{email}`，先保留投递窗口，成功后设为 [MailProperties.sendIntervalSeconds]
 * - 每日计数：`mail:verification:daily:{email}`，首次自增起 24 小时失效
 * - IP 计数：`mail:verification:ip:{ip}`，首次自增起 1 小时失效；达 [MailProperties.ipHourlyLimit] 后拒绝
 *
 * 验证码载荷以 Redis Hash 存放（HGETALL 可直读），不引入额外的序列化依赖；
 * 验证码本身使用 [SecureRandom] 生成、常量时间比对（[MessageDigest.isEqual]），
 * 与 [top.foxball.shopmall.service.FileLinkSigner] 的签名比对方式一致。
 */
@Service
class MailServiceImpl(
    private val mailSender: JavaMailSender,
    private val redis: StringRedisTemplate,
    private val properties: MailProperties,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
) : MailService {

    private val codes = redis.opsForHash<String, String>()
    private val verificationEmailTemplate = ClassPathResource("templates/mail/verification-code.html")
        .inputStream
        .bufferedReader(StandardCharsets.UTF_8)
        .use { it.readText() }

    override fun sendCode(email: String, userAgent: String, userId: Long?, ip: String) {
        val target = normalizeAccountEmail(email)

        // 单 IP 频率限制：限制同一来源 IP 跨邮箱的发送总量，防止遍历邮箱轰炸
        val ipCountKey = ipKey(ip)
        val sentFromIp = redis.opsForValue().get(ipCountKey)?.toLongOrNull() ?: 0L
        if (sentFromIp >= properties.ipHourlyLimit) {
            throw VerificationCodeRateLimitException("请求过于频繁，请稍后再试")
        }
        // 每日上限：超过则拒绝，防止针对单一邮箱的持续骚扰
        val dailyKey = dailyKey(target)
        val sentToday = redis.opsForValue().get(dailyKey)?.toLongOrNull() ?: 0L
        if (sentToday >= properties.dailyLimit) {
            throw VerificationCodeRateLimitException("今日验证码发送次数已达上限")
        }

        val lockValue = UUID.randomUUID().toString()
        val deliveryLease = Duration.ofSeconds(maxOf(properties.ttlSeconds, properties.sendIntervalSeconds))
        if (redis.opsForValue().setIfAbsent(
                lockKey(target), lockValue, deliveryLease,
            ) != true
        ) {
            throw VerificationCodeRateLimitException("验证码发送过于频繁，请稍后再试")
        }

        val code = generateCode()
        try {
            sendMail(target, code)
            // 只有本次投递仍持有发送窗口时，才替换验证码并重置校验次数。
            if (redis.execute(
                    publishCode,
                    listOf(lockKey(target), codeKey(target), attemptsKey(target)),
                    lockValue, code, userAgent, userId?.toString().orEmpty(),
                    properties.ttlSeconds.toString(), properties.sendIntervalSeconds.toString(),
                ) != 1L
            ) {
                throw EmailSendFailedException()
            }
        } catch (ex: RuntimeException) {
            runCatching { redis.execute(releaseSendLock, listOf(lockKey(target)), lockValue) }
                .onFailure(ex::addSuppressed)
            throw ex
        }

        // 投递成功后累计当日次数与 IP 计数（均为首次自增时设置 TTL）
        incrementWithTtl(dailyKey, Duration.ofDays(1))
        incrementWithTtl(ipCountKey, Duration.ofHours(1))
    }

    override fun verifyCode(email: String, code: String, userAgent: String, userId: Long?) {
        verifyCode(email, code, userAgent, userId, reserveInTransaction = false) {}
    }

    override fun verifyCode(email: String, code: String, userAgent: String, userId: Long?, beforeConsume: () -> Unit) {
        verifyCode(email, code, userAgent, userId, reserveInTransaction = true, beforeConsume = beforeConsume)
    }

    private fun verifyCode(
        email: String,
        code: String,
        userAgent: String,
        userId: Long?,
        reserveInTransaction: Boolean,
        beforeConsume: () -> Unit,
    ) {
        val target = normalizeAccountEmail(email)
        val attemptsKey = attemptsKey(target)
        val codeKey = codeKey(target)

        // 频率限制：同一邮箱错误次数达上限即拒绝，避免对 6 位验证码暴力枚举
        val failed = redis.opsForValue().get(attemptsKey)?.toIntOrNull() ?: 0
        if (failed >= properties.maxAttempts) {
            throw VerificationCodeRateLimitException("验证码错误次数过多，请重新获取验证码")
        }

        val fields = codes.entries(codeKey)
        if (fields.isEmpty()) throw VerificationCodeInvalidException()
        val storedCode = fields[FIELD_CODE] ?: throw VerificationCodeInvalidException()
        val storedUa = fields[FIELD_UA] ?: throw VerificationCodeInvalidException()
        val storedUid = fields[FIELD_UID]?.takeIf { it.isNotEmpty() }?.toLongOrNull()

        // 验证码常量时间比对；UA 与 userId 必须与签发时一致，杜绝跨客户端/跨场景重放
        val supplied = code.trim().toByteArray(StandardCharsets.US_ASCII)
        val matched = MessageDigest.isEqual(storedCode.toByteArray(StandardCharsets.US_ASCII), supplied) &&
            storedUa == userAgent &&
            storedUid == userId

        if (!matched) {
            // 记一次失败尝试（首次失败设置 TTL，与验证码一致）
            incrementWithTtl(attemptsKey, Duration.ofSeconds(properties.ttlSeconds))
            throw VerificationCodeInvalidException()
        }

        beforeConsume()
        val transactional = reserveInTransaction && TransactionSynchronizationManager.isActualTransactionActive() &&
            TransactionSynchronizationManager.isSynchronizationActive()
        val reservation = if (transactional) UUID.randomUUID().toString() else ""
        if (redis.execute(
                reserveOrConsumeCode, listOf(codeKey, attemptsKey),
                storedCode, storedUa, fields[FIELD_UID].orEmpty(), fields[FIELD_ISSUE_ID].orEmpty(), reservation,
            ) != 1L
        ) {
            throw VerificationCodeInvalidException()
        }
        if (transactional) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCompletion(status: Int) {
                    // 提交状态不明时让预占随原验证码过期。
                    val action = when (status) {
                        TransactionSynchronization.STATUS_COMMITTED -> "consume"
                        TransactionSynchronization.STATUS_ROLLED_BACK -> "release"
                        else -> return
                    }
                    redis.execute(completeReservation, listOf(codeKey, attemptsKey), reservation, action)
                }
            })
        }
    }

    private fun codeKey(email: String): String = "$KEY_PREFIX_CODE$email"
    private fun attemptsKey(email: String): String = "$KEY_PREFIX_ATTEMPTS$email"
    private fun lockKey(email: String): String = "$KEY_PREFIX_LOCK$email"
    private fun dailyKey(email: String): String = "$KEY_PREFIX_DAILY$email"
    private fun ipKey(ip: String): String = "$KEY_PREFIX_IP${ip.trim().lowercase()}"

    /** 自增计数器，仅在首次自增（值由 0→1）时设置 TTL，后续累加沿用同一窗口。 */
    private fun incrementWithTtl(key: String, ttl: Duration) {
        val updated = redis.opsForValue().increment(key) ?: 1L
        if (updated == 1L) redis.expire(key, ttl)
    }

    /** 按 [MailProperties.codeLength] 生成纯数字验证码，不足位前补零。 */
    private fun generateCode(): String {
        val bound = (0 until properties.codeLength).fold(1) { acc, _ -> acc * 10 }
        return secureRandom.nextInt(bound).toString().padStart(properties.codeLength, '0')
    }

    private fun sendMail(to: String, code: String) {
        try {
            val minutes = (properties.ttlSeconds / 60).coerceAtLeast(1)
            val html = verificationEmailTemplate
                .replace("{{verification_code}}", code)
                .replace("{{expiry_minutes}}", minutes.toString())
            val message = mailSender.createMimeMessage()
            MimeMessageHelper(message, true, "UTF-8").apply {
                setTo(to)
                setFrom(resolveFrom())
                setSubject("${properties.subjectPrefix} | Your verification code")
                setText(
                    "Your PELISSA verification code is $code. It expires in $minutes minutes. " +
                        "If you did not request this, you can safely ignore this email.",
                    html,
                )
            }
            mailSender.send(message)
        } catch (ex: Exception) {
            throw EmailSendFailedException()
        }
    }

    /** 发件人优先取配置；留空回退到 spring.mail.username。 */
    private fun resolveFrom(): String = properties.from.ifBlank { mailUsername }

    private companion object {
        val publishCode = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
                return 0
            end
            redis.call('DEL', KEYS[2], KEYS[3])
            redis.call('HSET', KEYS[2], 'issueId', ARGV[1], 'code', ARGV[2], 'ua', ARGV[3], 'uid', ARGV[4])
            redis.call('EXPIRE', KEYS[2], ARGV[5])
            redis.call('EXPIRE', KEYS[1], ARGV[6])
            return 1
            """.trimIndent(),
            Long::class.java,
        )
        val reserveOrConsumeCode = DefaultRedisScript(
            """
            if redis.call('HGET', KEYS[1], 'code') == ARGV[1]
                and redis.call('HGET', KEYS[1], 'ua') == ARGV[2]
                and redis.call('HGET', KEYS[1], 'uid') == ARGV[3]
                and (redis.call('HGET', KEYS[1], 'issueId') or '') == ARGV[4]
                and redis.call('HEXISTS', KEYS[1], 'reservation') == 0 then
                if ARGV[5] == '' then
                    redis.call('DEL', KEYS[1], KEYS[2])
                else
                    redis.call('HSET', KEYS[1], 'reservation', ARGV[5])
                end
                return 1
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )
        val releaseSendLock = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )
        val completeReservation = DefaultRedisScript(
            """
            if redis.call('HGET', KEYS[1], 'reservation') == ARGV[1] then
                if ARGV[2] == 'consume' then
                    return redis.call('DEL', KEYS[1], KEYS[2])
                end
                return redis.call('HDEL', KEYS[1], 'reservation')
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )
        const val KEY_PREFIX_CODE = "mail:verification:code:"
        const val KEY_PREFIX_ATTEMPTS = "mail:verification:attempts:"
        const val KEY_PREFIX_LOCK = "mail:verification:lock:"
        const val KEY_PREFIX_DAILY = "mail:verification:daily:"
        const val KEY_PREFIX_IP = "mail:verification:ip:"
        const val FIELD_CODE = "code"
        const val FIELD_UA = "ua"
        const val FIELD_UID = "uid"
        const val FIELD_ISSUE_ID = "issueId"
        val secureRandom = SecureRandom()
    }
}
