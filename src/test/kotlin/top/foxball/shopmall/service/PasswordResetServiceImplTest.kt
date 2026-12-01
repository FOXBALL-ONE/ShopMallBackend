package top.foxball.shopmall.service

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageRequest
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import top.foxball.shopmall.config.PasswordResetProperties
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.PasswordResetTokenInvalidException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.PasswordResetServiceImpl
import java.net.URI
import java.time.Duration
import java.util.Optional
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PasswordResetServiceImplTest {
    private val userRepository = mock(UserRepository::class.java)
    private val passwordEncoder = mock(PasswordEncoder::class.java)
    private val mailSender = mock(JavaMailSender::class.java)
    private val redis = mock(StringRedisTemplate::class.java)
    @Suppress("UNCHECKED_CAST")
    private val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val service = resetService(AdminAccessService(userRepository, "8:4e961a0a-1f09-4a32-8e2b-851f253dc270"))

    private fun resetService(adminAccess: AdminAccessService) = PasswordResetServiceImpl(
        userRepository = userRepository,
        passwordEncoder = passwordEncoder,
        mailSender = mailSender,
        redis = redis,
        properties = PasswordResetProperties(
            storefrontBaseUrl = URI.create("https://shop.pelissa.example"),
            from = "no-reply\u0040pelissa.test",
        ),
        mailUsername = "smtp\u0040pelissa.test",
        adminAccess = adminAccess,
        transactionManager = object : AbstractPlatformTransactionManager() {
            override fun doGetTransaction() = Any()
            override fun doBegin(transaction: Any, definition: org.springframework.transaction.TransactionDefinition) = Unit
            override fun doCommit(status: DefaultTransactionStatus) = Unit
            override fun doRollback(status: DefaultTransactionStatus) = Unit
        },
    )

    init {
        `when`(redis.opsForValue()).thenReturn(values)
    }

    @Test
    fun `unknown email returns without issuing a token or sending mail`() {
        `when`(userRepository.findIdsByNormalizedEmail("unknown\u0040pelissa.test", PageRequest.ofSize(2)))
            .thenReturn(emptyList())

        service.requestReset("  unknown\u0040pelissa.test  ")

        verify(mailSender, never()).send(any(MimeMessage::class.java))
        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any())
    }

    @Test
    fun `known email issues account-bound token and sends reset mail`() {
        val user = User(id = 7, email = "Customer\u0040pelissa.test", username = "customer")
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(userRepository.findIdsByNormalizedEmail("customer\u0040pelissa.test", PageRequest.ofSize(2)))
            .thenReturn(listOf(7L))
        `when`(userRepository.findById(7)).thenReturn(Optional.of(user))
        doReturn(true).`when`(values).setIfAbsent(
            "auth:password-reset:lock:7",
            "1",
            Duration.ofSeconds(60),
        )
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any())).thenReturn(1L)
        `when`(mailSender.createMimeMessage()).thenReturn(message)

        service.requestReset("customer\u0040pelissa.test")

        verify(userRepository).findIdsByNormalizedEmail("customer\u0040pelissa.test", PageRequest.ofSize(2))
        verify(values).setIfAbsent(
            "auth:password-reset:lock:7",
            "1",
            Duration.ofSeconds(60),
        )
        verify(mailSender).send(message)
        assertEquals(user.email, message.allRecipients.single().toString())
        assertEquals("PELISSA | Reset your password", message.subject)
    }

    @Test
    fun `valid token updates its bound account and revokes sessions`() {
        val user = User(7, "customer\u0040pelissa.test", "customer", "old-hash")
        `when`(values.get(any())).thenReturn("7")
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), eq("7"))).thenReturn(1L)
        `when`(userRepository.findByIdForUpdate(7)).thenReturn(user)
        `when`(passwordEncoder.encode("new-password-123")).thenReturn("new-password-hash")

        service.resetPassword("one-time-reset-token", "new-password-123")

        assertEquals("new-password-hash", user.password)
        verify(userRepository).saveAndFlush(user)
        assertEquals(1L, user.authVersion)
        verify(redis).execute<Long>(any(), any<List<String>>(), any())
    }

    @Test
    fun `missing or expired token cannot update a password`() {
        `when`(values.get(any())).thenReturn(null)

        assertFailsWith<PasswordResetTokenInvalidException> {
            service.resetPassword("expired-token", "new-password-123")
        }

        verify(userRepository, never()).saveAndFlush(any(User::class.java))
    }

    @Test
    fun `disabled account cannot consume a valid reset token`() {
        val user = User(7, "customer\u0040pelissa.test", "customer", "old-hash", enabled = false)
        `when`(values.get(any())).thenReturn("7")
        `when`(userRepository.findByIdForUpdate(7)).thenReturn(user)

        assertFailsWith<PasswordResetTokenInvalidException> {
            service.resetPassword("one-time-reset-token", "new-password-123")
        }

        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any())
        verify(userRepository, never()).saveAndFlush(any(User::class.java))
    }

    @Test
    fun `configured staff account cannot use storefront password recovery`() {
        val user = User(id = 8, email = "staff@pelissa.test", username = "staff")
        `when`(userRepository.findIdsByNormalizedEmail(user.email, PageRequest.ofSize(2))).thenReturn(listOf(8L))
        `when`(userRepository.findById(8)).thenReturn(Optional.of(user))
        `when`(userRepository.findByIdForUpdate(8)).thenReturn(user)
        `when`(values.get(any())).thenReturn("8")

        service.requestReset(user.email)
        assertFailsWith<PasswordResetTokenInvalidException> {
            service.resetPassword("one-time-reset-token", "new-password-123")
        }

        verify(mailSender, never()).send(any(MimeMessage::class.java))
        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any())
        verify(userRepository, never()).saveAndFlush(any(User::class.java))
    }

    @Test
    fun `database reset ticket is versioned and a successful reset advances the locked version once`() {
        val databaseRoles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(databaseRoles.databaseEnabled).thenReturn(true)
        `when`(databaseRoles.currentVersion(7)).thenReturn(4L)
        val service = resetService(AdminAccessService(userRepository, authorizationStore = databaseRoles))
        val user = User(id = 7, email = "customer@pelissa.test", password = "old-hash")
        `when`(userRepository.findIdsByNormalizedEmail(user.email, PageRequest.ofSize(2))).thenReturn(listOf(7L))
        `when`(userRepository.findById(7)).thenReturn(Optional.of(user))
        `when`(userRepository.findByIdForUpdate(7)).thenReturn(user)
        `when`(mailSender.createMimeMessage()).thenReturn(MimeMessage(Session.getInstance(Properties())))
        doReturn(true).`when`(values).setIfAbsent("auth:password-reset:lock:7", "1", Duration.ofSeconds(60))
        service.requestReset(user.email)
        verify(redis).execute<Long>(any(), any<List<String>>(), any(), eq("7:4"), any())

        `when`(values.get(any())).thenReturn("7:4")
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), eq("7:4"), eq("7:4"))).thenReturn(1L)
        `when`(passwordEncoder.encode("new-password-123")).thenReturn("new-hash")
        service.resetPassword("one-time-reset-token", "new-password-123")

        assertEquals("new-hash", user.password)
        val order = inOrder(userRepository, databaseRoles)
        order.verify(userRepository).findByIdForUpdate(7)
        order.verify(databaseRoles).currentVersion(7)
        order.verify(userRepository).saveAndFlush(user)
        order.verify(databaseRoles).advanceVersion(7)
        verify(databaseRoles).advanceVersion(7)
        assertEquals(0L, user.authVersion)
    }

    @Test
    fun `database reset rejects pre-cutover links and staff even with a current version`() {
        val databaseRoles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(databaseRoles.databaseEnabled).thenReturn(true)
        `when`(databaseRoles.currentVersion(7)).thenReturn(4L)
        val service = resetService(AdminAccessService(userRepository, authorizationStore = databaseRoles))
        val user = User(id = 7, email = "staff@pelissa.test", password = "old-hash")
        `when`(userRepository.findIdsByNormalizedEmail(user.email, PageRequest.ofSize(2))).thenReturn(listOf(7L))
        `when`(userRepository.findByIdForUpdate(7)).thenReturn(user)
        `when`(values.get(any())).thenReturn("7", "7:3", "7:4")

        assertFailsWith<PasswordResetTokenInvalidException> { service.resetPassword("legacy-token", "new-password-123") }
        assertFailsWith<PasswordResetTokenInvalidException> { service.resetPassword("previous-token", "new-password-123") }
        user.role = Role.SUPPORT
        service.requestReset(user.email)
        assertFailsWith<PasswordResetTokenInvalidException> { service.resetPassword("current-token", "new-password-123") }

        assertEquals("old-hash", user.password)
        verifyNoInteractions(mailSender)
        verify(redis, never()).execute<Long>(any(), any<List<String>>(), any(), any(), any())
        verify(databaseRoles, never()).advanceVersion(7)
    }
}
