package top.foxball.shopmall.service

import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.redis.core.HashOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.authentication.LoginTokenAuthenticationImpl
import top.foxball.shopmall.authentication.JwtService
import top.foxball.shopmall.authentication.TokenType
import top.foxball.shopmall.config.JwtProperties
import top.foxball.shopmall.config.MailProperties
import top.foxball.shopmall.config.PasswordResetProperties
import top.foxball.shopmall.controller.UserController
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.LengthUnit
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.PasswordResetTokenInvalidException
import top.foxball.shopmall.handler.PasswordResetUnavailableException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.handler.UsernameOrPasswordErrorException
import top.foxball.shopmall.handler.VerificationCodeInvalidException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AuthServiceImpl
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.MailServiceImpl
import top.foxball.shopmall.service.impl.PasswordResetServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import top.foxball.shopmall.service.impl.accountIdentityConflict
import top.foxball.shopmall.shared.ResponseBuilder
import top.foxball.shopmall.shared.RefreshTokenStore
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest(
    showSql = false,
    properties = ["shopmall.support.role-source=environment", "SUPPORT_STAFF_ACCOUNTS="],
)
@ActiveProfiles("test")
@Import(
    UserServiceImpl::class,
    AuthServiceImpl::class,
    CustomerReviewServiceImpl::class,
    AdminAccessService::class,
    SupportRoleAuthorizationStore::class,
    UserController::class,
    ResponseBuilder::class,
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccountDataConsistencyIntegrationTest @Autowired constructor(
    private val userRepository: UserRepository,
    private val users: UserService,
    private val auth: AuthService,
    private val adminAccess: AdminAccessService,
    private val userController: UserController,
    private val transactionManager: PlatformTransactionManager,
    private val jdbc: JdbcTemplate,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @MockitoBean
    private lateinit var loginAuthentication: LoginTokenAuthentication

    @MockitoBean
    private lateinit var refreshStore: RefreshTokenStore

    @MockitoBean
    private lateinit var fileService: FileService

    @MockitoBean
    private lateinit var mailService: MailService

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    @Test
    fun `address writes accept the current session and recheck the locked account in environment mode`() {
        val userId = createUser("address-session")
        val sessionVersion = UUID.randomUUID()
        `when`(refreshStore.sessionVersion(userId)).thenReturn(sessionVersion)
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val issued = jwt.issue(userId, TokenType.ACCESS, 60, role = "CUSTOMER", sessionVersion = sessionVersion)
        val claims = assertNotNull(jwt.verify(issued.token, TokenType.ACCESS))
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(userId, null, "ROLE_CUSTOMER")
            .apply { details = claims }
        try {
            val first = assertNotNull(users.createDeliveryAddress(userId, address(1)))
            val updated = assertNotNull(users.updateDeliveryAddress(userId, first.id, address(2)))
            assertEquals(first.id, updated.id)
            assertNotNull(users.saveDefaultDeliveryAddress(userId, address(2)))

            `when`(refreshStore.sessionVersion(userId)).thenReturn(UUID.randomUUID())
            assertFailsWith<TokenInvalidException> { users.createDeliveryAddress(userId, address(3)) }
            assertFailsWith<TokenInvalidException> { users.updateDeliveryAddress(userId, first.id, address(3)) }
            assertFailsWith<TokenInvalidException> { users.saveDefaultDeliveryAddress(userId, address(3)) }
            assertFailsWith<TokenInvalidException> { users.deleteDeliveryAddress(userId, first.id) }
            assertEquals(listOf(updated.id), users.getDeliveryAddresses(userId)?.map { it.id })

            `when`(refreshStore.sessionVersion(userId)).thenReturn(sessionVersion)
            assertEquals(true, users.deleteDeliveryAddress(userId, first.id))
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `profile writes recheck the locked account after an environment mode password change`() {
        val userId = createUser("profile-session")
        authenticateCustomer(userId)
        val originalSession = SecurityContextHolder.getContext().authentication
        assertEquals("Before", users.updateProfile(userId) { it.firstName = "Before" }?.firstName)
        SecurityContextHolder.clearContext()
        `when`(passwordEncoder.encode("forced-password")).thenReturn("forced-hash")
        val executor = Executors.newSingleThreadExecutor()
        val requestStarted = CountDownLatch(1)
        try {
            val waiting = assertNotNull(transactions.execute {
                assertTrue(users.updatePassword(userId, "forced-password"))
                executor.submit<Result<User?>> {
                    SecurityContextHolder.getContext().authentication = originalSession
                    try {
                        requestStarted.countDown()
                        runCatching { users.updateProfile(userId) { it.firstName = "Stale" } }
                    } finally {
                        SecurityContextHolder.clearContext()
                    }
                }.also {
                    assertTrue(requestStarted.await(5, SECONDS))
                    assertFailsWith<TimeoutException> { it.get(300, MILLISECONDS) }
                }
            })
            assertIs<TokenInvalidException>(waiting.get(5, SECONDS).exceptionOrNull())
            assertEquals("Before", userRepository.findById(userId).orElseThrow().firstName)
            authenticateCustomer(userId, version = 1)
            assertEquals("Current", users.updateProfile(userId) { it.firstName = "Current" }?.firstName)
        } finally {
            executor.shutdownNow()
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `customer password changes keep verification codes on failed validation and rollback and consume on commit`() {
        val email = "authenticated-change-password@example.test"
        val userId = createUser("authenticated-change-password", email)
        val storedCode = bindVerificationCode(email, userId)
        val issuedCode = storedCode.toMap()
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val authentication = LoginTokenAuthenticationImpl(jwt, JwtProperties(), userRepository, refreshStore, adminAccess)
        val initial = authentication.login(userRepository.findById(userId).orElseThrow(), "Browser")
        val claims = assertNotNull(jwt.verify(initial.accessToken, TokenType.ACCESS))
        `when`(passwordEncoder.matches("fixture-password", "fixture-hash")).thenReturn(true)
        `when`(passwordEncoder.encode("replacement-password")).thenReturn("replacement-hash")
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(
            userId, null, emptyList(),
        ).apply { details = claims }
        try {
            assertFailsWith<VerificationCodeInvalidException> {
                auth.changePassword(userId, "fixture-password", "replacement-password", "000000", "Browser")
            }
            verify(passwordEncoder, times(0)).matches("fixture-password", "fixture-hash")
            assertFailsWith<UsernameOrPasswordErrorException> {
                auth.changePassword(userId, "wrong-password", "replacement-password", "123456", "Browser")
            }
            assertEquals(issuedCode, storedCode)

            assertFailsWith<DataAccessResourceFailureException> {
                transactions.executeWithoutResult {
                    auth.changePassword(userId, "fixture-password", "replacement-password", "123456", "Browser")
                    assertNotNull(storedCode["reservation"])
                    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                        override fun beforeCommit(readOnly: Boolean) {
                            throw DataAccessResourceFailureException("Simulated password commit failure")
                        }
                    })
                }
            }
            assertEquals(issuedCode, storedCode)
            val rolledBack = userRepository.findById(userId).orElseThrow()
            assertEquals("fixture-hash", rolledBack.password)
            assertTrue(adminAccess.matchesSessionIdentity(rolledBack, claims))

            auth.changePassword(userId, "fixture-password", "replacement-password", "123456", "Browser")
            val committed = userRepository.findById(userId).orElseThrow()
            assertEquals("replacement-hash", committed.password)
            assertEquals(1L, committed.authVersion)
            assertTrue(storedCode.isEmpty())
            assertFailsWith<TokenInvalidException> {
                transactions.executeWithoutResult { authentication.refresh(initial.refreshJwt, "Browser") }
            }
            assertFailsWith<TokenInvalidException> {
                auth.changePassword(userId, "fixture-password", "replacement-password", "123456", "Browser")
            }
            val renewed = authentication.login(committed, "Browser")
            assertTrue(adminAccess.matchesSessionIdentity(committed, assertNotNull(jwt.verify(renewed.accessToken, TokenType.ACCESS))))
            authenticateCustomer(userId, version = 1)
            `when`(passwordEncoder.matches("replacement-password", "replacement-hash")).thenReturn(true)
            assertFailsWith<VerificationCodeInvalidException> {
                auth.changePassword(userId, "replacement-password", "another-password", "123456", "Browser")
            }
            verify(passwordEncoder, times(0)).matches("replacement-password", "replacement-hash")
            verifyNoInteractions(loginAuthentication)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `bulk soft deletion commits the state and session versions together`() {
        val ids = listOf(createUser("batch-session-first"), createUser("batch-session-second"))
        transactions.executeWithoutResult { result ->
            assertTrue(users.deleteUsersByIds(ids))
            result.setRollbackOnly()
        }
        for (id in ids) {
            val account = userRepository.findById(id).orElseThrow()
            assertTrue(account.enabled)
            assertEquals(Status.ACTIVE, account.status)
            assertEquals(0L, account.authVersion)
        }

        assertTrue(users.deleteUsersByIds(ids))
        assertTrue(users.deleteUsersByIds(ids))
        for (id in ids) {
            val account = userRepository.findById(id).orElseThrow()
            assertEquals(Status.DELETED, account.status)
            assertEquals(1L, account.authVersion)
        }
        verifyNoInteractions(loginAuthentication)
    }

    @Test
    fun `deleting the first address retains the UUIDs order and existing default of surviving rows`() {
        val userId = createUser("shifted-addresses")
        val first = assertNotNull(users.createDeliveryAddress(userId, address(1)))
        val second = assertNotNull(users.createDeliveryAddress(userId, address(2)))
        val third = assertNotNull(users.createDeliveryAddress(userId, address(3).copy(isDefault = true)))

        assertEquals(true, users.deleteDeliveryAddress(userId, first.id))
        val retained = assertNotNull(users.getDeliveryAddresses(userId))
        assertEquals(listOf(second.id, third.id), retained.map { it.id })
        assertEquals(listOf(second.address1, third.address1), retained.map { it.address1 })
        assertEquals(listOf(third.id), retained.filter { it.isDefault }.map { it.id })
        assertNull(users.getDeliveryAddress(userId, first.id))

        assertEquals(true, users.deleteDeliveryAddress(userId, third.id))
        assertEquals(second.id, users.getDeliveryAddresses(userId)?.single()?.takeIf { it.isDefault }?.id)
    }

    @Test
    fun `two concurrent address additions enforce the capacity and preserve one default`() {
        val userId = createUser("address-capacity")
        transactions.executeWithoutResult {
            (1..19).forEach { assertNotNull(users.createDeliveryAddress(userId, address(it))) }
        }
        val executor = Executors.newSingleThreadExecutor()
        val secondStarted = CountDownLatch(1)
        try {
            val second = assertNotNull(transactions.execute {
                assertNotNull(users.createDeliveryAddress(userId, address(20).copy(isDefault = true)))
                executor.submit<Result<DeliveryAddressItem?>> {
                    secondStarted.countDown()
                    runCatching { users.createDeliveryAddress(userId, address(21).copy(isDefault = true)) }
                }.also {
                    assertTrue(secondStarted.await(5, SECONDS))
                    assertFailsWith<TimeoutException> { it.get(300, MILLISECONDS) }
                }
            })
            assertIs<ParamErrorException>(second.get(5, SECONDS).exceptionOrNull())
            val addresses = assertNotNull(users.getDeliveryAddresses(userId))
            assertEquals(20, addresses.size)
            assertEquals(address(20).address1, addresses.single { it.isDefault }.address1)
            assertEquals(20, addresses.map { it.id }.toSet().size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `public registration canonicalizes a new email and reports duplicate username and legacy email`() {
        createUser("existing-account", "Legacy.Email@example.test")
        `when`(passwordEncoder.encode("fixture-password")).thenReturn("fixture-hash")
        val mvc = MockMvcBuilders.standaloneSetup(UserController(users, mailService, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()

        mvc.perform(registration("Reserved.User@example.test", "new-account"))
            .andExpect(status().isOk)
        assertEquals("reserved.user@example.test", userRepository.findByUsername("new-account")?.email)

        mvc.perform(registration("other@example.test", "existing-account"))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.message").value("用户名已存在"))
        mvc.perform(registration("legacy.email@example.test", "another-account"))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.message").value("邮箱已存在"))
    }

    @Test
    fun `database unique violations map to the responsible account field`() {
        createUser("identity-db-constraint", "existing-db@example.test")
        val usernameConflict = assertFailsWith<DataIntegrityViolationException> {
            createUser("identity-db-constraint", "other-db@example.test")
        }
        val emailConflict = assertFailsWith<DataIntegrityViolationException> {
            createUser("identity-db-other", "existing-db@example.test")
        }
        assertEquals("用户名已存在", usernameConflict.accountIdentityConflict()?.message)
        assertEquals("邮箱已存在", emailConflict.accountIdentityConflict()?.message)
    }

    @Test
    fun `registration rollback releases its verification code and retry consumes it after commit`() {
        val email = "registration-rollback@example.test"
        val stored = bindVerificationCode(email, null)
        val issuedCode = stored.toMap()
        var failCommit = true
        doAnswer {
            assertNotNull(stored["reservation"])
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) {
                    if (failCommit) throw DataAccessResourceFailureException("Simulated registration commit failure")
                }
            })
            "fixture-hash"
        }.`when`(passwordEncoder).encode("fixture-password")

        assertFailsWith<DataAccessResourceFailureException> {
            userController.createUser("Browser", email, "registration-first", "fixture-password", "123456", null, null, false)
        }
        assertNull(userRepository.findByUsername("registration-first"))
        assertEquals(issuedCode, stored)

        failCommit = false
        val created = userController.createUser(
            "Browser", email, "registration-retry", "fixture-password", "123456", null, null, false,
        )
        assertEquals(200, created.statusCode.value())
        assertEquals(email, userRepository.findByUsername("registration-retry")?.email)
        assertTrue(stored.isEmpty())
        assertFailsWith<VerificationCodeInvalidException> {
            userController.createUser("Browser", email, "registration-repeat", "fixture-password", "123456", null, null, false)
        }
    }

    private fun bindVerificationCode(email: String, userId: Long?): MutableMap<String, String> {
        val codeKey = "mail:verification:code:$email"
        val attemptsKey = "mail:verification:attempts:$email"
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        @Suppress("UNCHECKED_CAST")
        val codes = mock(HashOperations::class.java) as HashOperations<String, String, String>
        val issuedCode = mapOf("code" to "123456", "ua" to "Browser", "uid" to userId?.toString().orEmpty(), "issueId" to "fixture-issue")
        val stored = issuedCode.toMutableMap()
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(redis.opsForHash<String, String>()).thenReturn(codes)
        `when`(codes.entries(codeKey)).thenAnswer { stored.toMap() }
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any(), any(), any())).thenAnswer {
            assertEquals(listOf(codeKey, attemptsKey), it.getArgument(1))
            assertEquals(issuedCode.getValue("uid"), it.getArgument(4))
            assertEquals(issuedCode.getValue("issueId"), it.getArgument(5))
            val reservation = it.getArgument<String>(6)
            assertTrue(reservation.isNotBlank())
            assertNull(stored.put("reservation", reservation))
            1L
        }
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any())).thenAnswer {
            assertEquals(listOf(codeKey, attemptsKey), it.getArgument(1))
            assertEquals(stored["reservation"], it.getArgument(2))
            when (it.getArgument<String>(3)) {
                "consume" -> stored.clear()
                "release" -> stored.remove("reservation")
                else -> error("Unexpected reservation completion")
            }
            1L
        }
        val verification = MailServiceImpl(mock(JavaMailSender::class.java), redis, MailProperties(), "")
        doAnswer {
            verification.verifyCode(email, it.getArgument(1), "Browser", userId, it.getArgument(4))
            null
        }.`when`(mailService).verifyCode(
            eq(email) ?: "", any<String>() ?: "", eq("Browser") ?: "",
            if (userId == null) isNull<Long>() else eq(userId), any<() -> Unit>() ?: {},
        )
        return stored
    }

    @Test
    fun `avatar writes lock a changed normalized reference and purge clears only the deleted account reference`() {
        val owner = createUser("avatar-owner")
        val otherUser = createUser("avatar-reference")
        val avatar = "/api/products/images/9b44aa3f-45dd-4d09-8535-6e772f10e91a"
        doAnswer {
            assertNull(jdbc.queryForObject("select avatar from users where id = ?", String::class.java, owner))
            null
        }.`when`(fileService).lockManagedImageReferences(setOf(avatar))
        authenticateCustomer(owner)
        try {
            assertEquals(avatar, users.updateProfile(owner) { it.avatar = " $avatar " }?.avatar)
            assertEquals(avatar, users.updateProfile(owner) { it.avatar = avatar }?.avatar)
        } finally {
            SecurityContextHolder.clearContext()
        }
        verify(fileService).lockManagedImageReferences(setOf(avatar))

        // The second user also references this image. The purge must leave that reference for file cleanup to check.
        transactions.executeWithoutResult {
            jdbc.update("update users set avatar = ? where id = ?", avatar, otherUser)
        }
        assertTrue(users.deleteUserById(owner))
        doAnswer {
            assertNull(jdbc.queryForObject("select avatar from users where id = ?", String::class.java, owner))
            assertEquals(avatar, jdbc.queryForObject("select avatar from users where id = ?", String::class.java, otherUser))
            null
        }.`when`(fileService).deleteAllByOwnerIds(listOf(owner))
        assertTrue(users.purgeUserById(owner))
        verify(fileService).deleteAllByOwnerIds(listOf(owner))
        assertEquals(avatar, userRepository.findById(otherUser).orElseThrow().avatar)
    }

    @Test
    fun `profile update retains omitted fields and persists explicit clears`() {
        val userId = createUser("profile-clears")
        val phone = "+12025550108"
        val birthday = LocalDate.of(2000, 2, 29)
        val avatar = "https://images.example.test/profile.png"
        val bust = BigDecimal("90.00")
        val mvc = MockMvcBuilders.standaloneSetup(UserController(users, mailService, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()

        authenticateCustomer(userId)
        try {
            users.updateProfile(userId) {
                it.phone = phone
                it.birthday = birthday
                it.avatar = avatar
                it.locale = "ru-RU"
                it.currency = "EUR"
                it.marketingConsent = true
                it.bust = bust
                it.lengthUnit = LengthUnit.CM
            }
            mvc.perform(put("/api/users/{id}", userId).queryParam("first_name", "Customer"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.phone").value(phone))
                .andExpect(jsonPath("$.data.avatar").value(avatar))
            val beforeClear = userRepository.findById(userId).orElseThrow()
            assertEquals(birthday, beforeClear.birthday)

            mvc.perform(put("/api/users/{id}", userId).queryParam("phone", "").queryParam("birthday", "2001-02-29"))
                .andExpect(status().isBadRequest)
            assertEquals(phone, userRepository.findById(userId).orElseThrow().phone)

            mvc.perform(put("/api/users/{id}", userId).queryParam("phone", ""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.phone").value(nullValue()))
                .andExpect(jsonPath("$.data.avatar").value(avatar))
            assertEquals(birthday, userRepository.findById(userId).orElseThrow().birthday)

            mvc.perform(put("/api/users/{id}", userId).queryParam("birthday", "").queryParam("avatar", ""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.phone").value(nullValue()))
                .andExpect(jsonPath("$.data.birthday").value(nullValue()))
                .andExpect(jsonPath("$.data.avatar").value(nullValue()))
                .andExpect(jsonPath("$.data.locale").value("ru-RU"))
                .andExpect(jsonPath("$.data.currency").value("EUR"))
                .andExpect(jsonPath("$.data.marketing_consent").value(true))

            val cleared = userRepository.findById(userId).orElseThrow()
            assertNull(cleared.phone)
            assertNull(cleared.birthday)
            assertNull(cleared.avatar)
            assertEquals("Customer", cleared.firstName)
            assertEquals("ru-RU", cleared.locale)
            assertEquals("EUR", cleared.currency)
            assertTrue(cleared.marketingConsent)
            assertEquals(0, bust.compareTo(assertNotNull(cleared.bust)))
            assertEquals(LengthUnit.CM, cleared.lengthUnit)

            mvc.perform(
                put("/api/users/{id}", userId)
                    .queryParam("birthday", birthday.toString())
                    .queryParam("phone", phone),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.phone").value(phone))
                .andExpect(jsonPath("$.data.avatar").value(nullValue()))
            val restored = userRepository.findById(userId).orElseThrow()
            assertEquals(birthday, restored.birthday)
            assertEquals(phone, restored.phone)
            verify(fileService).lockManagedImageReferences(setOf(avatar))
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `legacy username containing at sign can still sign in with its verified email`() {
        val userId = createUser("legacy@customer", "Legacy.At@example.test")
        `when`(passwordEncoder.matches("fixture-password", "fixture-hash")).thenReturn(true)
        val login = LoginTokenAuthentication.LoginResult(
            "test-access", 60, userId,
            LoginTokenAuthentication.LoginResult.UserInfo(
                "legacy@customer", "Legacy.At@example.test", "", "", null, "CUSTOMER", null, null,
            ),
            "test-refresh",
        )
        `when`(loginAuthentication.login(any(User::class.java) ?: User(), eq("test-browser") ?: "", eq(false)))
            .thenReturn(login)

        assertEquals(userId, auth.login("legacy.at@example.test", "fixture-password", "test-browser", "127.0.0.1", false).userId)
        assertNotNull(userRepository.findById(userId).orElseThrow().lastLoginAt)
    }

    @Test
    fun `email login is case insensitive and leaves ambiguous legacy accounts to username login`() {
        val first = createUser("legacy-login", "Legacy.Login@example.test")
        `when`(passwordEncoder.matches("fixture-password", "fixture-hash")).thenReturn(true)
        val login = LoginTokenAuthentication.LoginResult(
            "test-access", 60, first,
            LoginTokenAuthentication.LoginResult.UserInfo(
                "legacy-login", "Legacy.Login@example.test", "", "", null, "CUSTOMER", null, null,
            ),
            "test-refresh",
        )
        `when`(loginAuthentication.login(any(User::class.java) ?: User(), eq("test-browser") ?: "", eq(false)))
            .thenReturn(login)
        assertEquals(first, auth.login("LEGACY.LOGIN@example.test", "fixture-password", "test-browser", "127.0.0.1", false).userId)

        createUser("legacy-login-other", "legacy.login@example.test")
        assertFailsWith<UsernameOrPasswordErrorException> {
            auth.login("legacy.login@example.test", "fixture-password", "test-browser", "127.0.0.1", false)
        }
        assertEquals(first, auth.login("legacy-login", "fixture-password", "test-browser", "127.0.0.1", false).userId)
        val mailSender = mock(JavaMailSender::class.java)
        val redis = mock(StringRedisTemplate::class.java)
        resetService(mailSender, redis).requestReset("legacy.login@example.test")
        verifyNoInteractions(mailSender, redis)
    }

    @Test
    fun `a valid reset link survives rollback at commit and works once after retry`() {
        val userId = createUser("reset-commit")
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val refreshStore = mock(RefreshTokenStore::class.java)
        val authentication = LoginTokenAuthenticationImpl(jwt, JwtProperties(), userRepository, refreshStore, adminAccess)
        val userBefore = userRepository.findById(userId).orElseThrow()
        val originalSession = authentication.login(userBefore, "test-browser")
        val accessBefore = assertNotNull(jwt.verify(originalSession.accessToken, TokenType.ACCESS))
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        var owner = userId.toString()
        `when`(values.get(any())).thenAnswer { owner }
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any(), any())).thenAnswer { invocation ->
            val tokenDigest = invocation.getArgument<String>(2)
            assertEquals(
                listOf("auth:password-reset:token:$tokenDigest", "auth:password-reset:user:$userId"),
                invocation.getArgument<List<String>>(1),
            )
            val expected = invocation.getArgument<String>(3)
            val original = invocation.getArgument<String>(4)
            if (owner != expected && owner != original) 0L else {
                owner = expected
                1L
            }
        }
        `when`(redis.execute<Long>(any(), any<List<String>>(), any()))
            .thenThrow(RedisConnectionFailureException("Simulated post-commit reset cache cleanup failure"))
        var failCommit = true
        var transactionCompletion: Int? = null
        doAnswer {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) {
                    assertEquals(
                        "replacement-hash",
                        jdbc.queryForObject("select password from users where id = ?", String::class.java, userId),
                    )
                    if (failCommit) {
                        throw DataAccessResourceFailureException("Simulated storage failure before commit")
                    }
                }

                override fun afterCompletion(status: Int) {
                    transactionCompletion = status
                }
            })
            "replacement-hash"
        }.`when`(passwordEncoder).encode("replacement-password")
        val service = resetService(mock(JavaMailSender::class.java), redis)

        assertFailsWith<PasswordResetUnavailableException> {
            service.resetPassword("valid-fixture-link", "replacement-password")
        }
        assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, transactionCompletion)
        val rolledBack = userRepository.findById(userId).orElseThrow()
        assertEquals("fixture-hash", rolledBack.password)
        assertEquals(0L, rolledBack.authVersion)
        assertTrue(adminAccess.matchesSessionIdentity(rolledBack, accessBefore))
        verify(redis, times(0)).execute<Long>(any(), any<List<String>>(), any())
        assertTrue(owner.startsWith("$userId:password:"))
        val boundOwner = owner

        failCommit = false
        service.resetPassword("valid-fixture-link", "replacement-password")
        assertEquals(TransactionSynchronization.STATUS_COMMITTED, transactionCompletion)
        val committed = userRepository.findById(userId).orElseThrow()
        assertEquals("replacement-hash", committed.password)
        assertEquals(1L, committed.authVersion)
        assertTrue(!adminAccess.matchesSessionIdentity(committed, accessBefore))
        assertFailsWith<TokenInvalidException> {
            transactions.executeWithoutResult { authentication.refresh(originalSession.refreshJwt, "test-browser") }
        }
        val renewed = authentication.login(committed, "test-browser")
        assertTrue(adminAccess.matchesSessionIdentity(committed, assertNotNull(jwt.verify(renewed.accessToken, TokenType.ACCESS))))
        assertFailsWith<PasswordResetTokenInvalidException> {
            service.resetPassword("valid-fixture-link", "replacement-password")
        }
        assertEquals(boundOwner, owner)
        verify(redis, times(2)).execute<Long>(any(), any<List<String>>(), any(), any(), any())
        verify(redis).execute<Long>(any(), any<List<String>>(), any())
    }

    private fun authenticateCustomer(userId: Long, version: Long = 0L) {
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val issued = jwt.issue(userId, TokenType.ACCESS, 60, role = "CUSTOMER", environmentAuthVersion = version)
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(userId, null, "ROLE_CUSTOMER")
            .apply { details = assertNotNull(jwt.verify(issued.token, TokenType.ACCESS)) }
    }

    private fun createUser(username: String, email: String = "$username@example.test"): Long =
        requireNotNull(userRepository.saveAndFlush(
            User(email = email, username = username, password = "fixture-hash", emailVerified = true),
        ).id)

    private fun registration(email: String, username: String) =
        post("/api/users/Register")
            .param("email", email)
            .param("username", username)
            .param("password", "fixture-password")
            .param("verification_code", "123456")

    private fun address(number: Int) =
        DeliveryAddressItem(
            name = "Customer",
            phone = "+12025550100",
            country = "US",
            city = "Austin",
            address1 = "$number Test Street",
        )

    private fun resetService(mailSender: JavaMailSender, redis: StringRedisTemplate) =
        PasswordResetServiceImpl(
            userRepository, passwordEncoder, mailSender, redis,
            PasswordResetProperties(storefrontBaseUrl = URI.create("https://shop.example.test")),
            "no-reply@example.test", adminAccess, transactionManager,
        )
}
