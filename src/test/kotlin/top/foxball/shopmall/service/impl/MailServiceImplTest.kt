package top.foxball.shopmall.service.impl

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.HashOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.mail.javamail.JavaMailSender
import top.foxball.shopmall.config.MailProperties
import top.foxball.shopmall.handler.EmailSendFailedException
import top.foxball.shopmall.handler.UserAlreadyExistsException
import top.foxball.shopmall.handler.VerificationCodeRateLimitException
import java.time.Duration
import java.util.Properties
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MailServiceImplTest {
    private val email = "customer@example.test"
    private val lockKey = "mail:verification:lock:$email"
    private val codeKey = "mail:verification:code:$email"
    private val attemptsKey = "mail:verification:attempts:$email"
    private val redis = mock(StringRedisTemplate::class.java)
    private val sender = mock(JavaMailSender::class.java)

    @Suppress("UNCHECKED_CAST")
    private val values = mock(ValueOperations::class.java) as ValueOperations<String, String>

    @Suppress("UNCHECKED_CAST")
    private val codes = mock(HashOperations::class.java) as HashOperations<String, String, String>

    init {
        `when`(redis.opsForHash<String, String>()).thenReturn(codes)
        `when`(redis.opsForValue()).thenReturn(values)
    }

    private val service = MailServiceImpl(sender, redis, MailProperties(), "shop@example.test")

    @Test
    fun `verified signup code is kept when the account fields conflict and consumed for the corrected form`() {
        `when`(codes.entries(codeKey))
            .thenReturn(mapOf("code" to "123456", "ua" to "Browser", "uid" to ""))

        assertFailsWith<UserAlreadyExistsException> {
            service.verifyCode(email, "123456", "Browser", null) {
                throw UserAlreadyExistsException("用户名已存在")
            }
        }
        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any())

        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any())).thenReturn(1L)
        var available = false
        service.verifyCode(email, "123456", "Browser", null) { available = true }
        assertTrue(available)
        verify(redis).execute<Long>(any(), eq(listOf(codeKey, attemptsKey)), eq("123456"), eq("Browser"), eq(""), eq(""), eq(""))
    }

    @Test
    fun `only the holder of the email sending window delivers and publishes a verification code`() {
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(sender.createMimeMessage()).thenReturn(message)
        `when`(values.setIfAbsent(eq(lockKey) ?: "", any<String>() ?: "", eq(Duration.ofSeconds(300)) ?: Duration.ZERO))
            .thenReturn(true, false)
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any(), any())).thenReturn(1L)
        doAnswer {
            assertFailsWith<VerificationCodeRateLimitException> {
                service.sendCode(email, "Other browser", null, "127.0.0.2")
            }
            null
        }.`when`(sender).send(message)

        service.sendCode(" ${email.uppercase()} ", "Browser", null, "127.0.0.1")

        verify(sender).send(message)
        verify(redis).execute<Long>(
            any(), eq(listOf(lockKey, codeKey, attemptsKey)), any(), any(), eq("Browser"), eq(""), eq("300"), eq("60"),
        )
        verify(values).increment("mail:verification:daily:$email")
    }

    @Test
    fun `failed delivery releases its own sending window and a later request can send normally`() {
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(sender.createMimeMessage()).thenReturn(message)
        `when`(values.setIfAbsent(eq(lockKey) ?: "", any<String>() ?: "", eq(Duration.ofSeconds(300)) ?: Duration.ZERO))
            .thenReturn(true)
        doThrow(IllegalStateException("Simulated mail failure")).doNothing().`when`(sender).send(message)
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any(), any())).thenReturn(1L)

        assertFailsWith<EmailSendFailedException> { service.sendCode(email, "Browser", null, "127.0.0.1") }
        verify(redis).execute<Long>(any(), eq(listOf(lockKey)), any())
        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any(), any())
        verify(values, never()).increment("mail:verification:daily:$email")

        service.sendCode(email, "Browser", null, "127.0.0.1")
        verify(values).increment("mail:verification:daily:$email")
    }
}
