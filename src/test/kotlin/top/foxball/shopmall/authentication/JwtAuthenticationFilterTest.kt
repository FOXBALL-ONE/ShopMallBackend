package top.foxball.shopmall.authentication

import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import top.foxball.shopmall.config.DevTokenManager
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.AccessTokenExpiredException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.SupportRoleAuthorizationStore
import top.foxball.shopmall.shared.RefreshTokenStore
import java.util.Optional
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JwtAuthenticationFilterTest {
    private val jwtService = JwtService("test-secret-with-at-least-thirty-two-bytes")
    private val userRepository = mock(UserRepository::class.java)
    private val store = mock(RefreshTokenStore::class.java)
    private val devTokenManager = mock(DevTokenManager::class.java)
    private val filter = JwtAuthenticationFilter(
        jwtService, userRepository, AdminAccessService(userRepository), store, devTokenManager,
    )

    @AfterTest
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `recognized development token follows the current account and session version`() {
        val user = User(id = 42, role = Role.ADMIN)
        val version = UUID.randomUUID()
        val token = jwtService.issue(42, TokenType.ACCESS, 60, role = "ADMIN", sessionVersion = version, development = true)
        val claims = assertNotNull(jwtService.verify(token.token, TokenType.ACCESS))
        `when`(devTokenManager.isFixedToken(claims)).thenReturn(true)
        `when`(devTokenManager.fixedTokenUserId(claims)).thenReturn(42)
        `when`(userRepository.findById(42)).thenReturn(Optional.of(user))
        `when`(store.sessionVersion(42)).thenReturn(version)

        fun authenticate(): Long? {
            SecurityContextHolder.clearContext()
            val request = MockHttpServletRequest("GET", "/admin/api/session").apply {
                addHeader("Authorization", "Bearer ${token.token}")
            }
            filter.doFilter(request, MockHttpServletResponse(), mock(FilterChain::class.java))
            return SecurityContextHolder.getContext().authentication?.principal as? Long
        }

        assertEquals(42L, authenticate())
        user.status = Status.INACTIVE
        assertNull(authenticate())
        user.status = Status.ACTIVE
        `when`(store.sessionVersion(42)).thenReturn(UUID.randomUUID())
        assertNull(authenticate())
    }

    @Test
    fun `async dispatch restores administrator authentication from bearer token`() {
        `when`(userRepository.findById(42)).thenReturn(Optional.of(User(id = 42, role = Role.ADMIN)))
        val accessToken = jwtService.issue(
            userId = 42,
            type = TokenType.ACCESS,
            ttlSeconds = 60,
            role = "ADMIN",
        ).token
        val request = MockHttpServletRequest("GET", "/admin/api/logs/live").apply {
            dispatcherType = DispatcherType.ASYNC
            addHeader("Authorization", "Bearer $accessToken")
        }
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)

        filter.doFilter(request, response, chain)

        val authentication = assertNotNull(SecurityContextHolder.getContext().authentication)
        assertEquals(42L, authentication.principal)
        assertTrue(authentication.authorities.any { it.authority == "ROLE_ADMIN" })
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `access for an earlier session version is revoked while freshly issued access works`() {
        val userId = 42L
        val previous = UUID.randomUUID()
        val current = UUID.randomUUID()
        `when`(userRepository.findById(userId)).thenReturn(Optional.of(User(id = userId, role = Role.ADMIN)))
        `when`(store.sessionVersion(userId)).thenReturn(current)
        for (version in listOf(previous, current)) {
            val token = jwtService.issue(userId, TokenType.ACCESS, 60, role = "ADMIN", sessionVersion = version)
            val request = MockHttpServletRequest("GET", "/admin/api/session").apply {
                addHeader("Authorization", "Bearer ${token.token}")
            }
            filter.doFilter(request, MockHttpServletResponse(), mock(FilterChain::class.java))
            val authentication = SecurityContextHolder.getContext().authentication
            if (version == previous) assertNull(authentication) else assertEquals(userId, authentication?.principal)
        }
    }

    @Test
    fun `expired access token is marked with dedicated exception`() {
        val accessToken = jwtService.issue(
            userId = 42,
            type = TokenType.ACCESS,
            ttlSeconds = 1,
            role = "ADMIN",
        ).token
        Thread.sleep(1_100)
        val request = MockHttpServletRequest("GET", "/admin/api/logs/live").apply {
            addHeader("Authorization", "Bearer $accessToken")
        }
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)

        filter.doFilter(request, response, chain)

        val exception = assertIs<AccessTokenExpiredException>(
            request.getAttribute(JwtAuthenticationFilter.ACCESS_TOKEN_EXPIRED_ATTRIBUTE),
        )
        assertEquals("Access Token 已过期", exception.message)
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `database access validates version and preserves the original claims for the locked staff write`() {
        val user = User(id = 42, role = Role.SUPPORT)
        val roles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(roles.databaseEnabled).thenReturn(true)
        `when`(roles.currentVersion(42)).thenReturn(4L)
        `when`(userRepository.findById(42)).thenReturn(Optional.of(user))
        `when`(userRepository.findByIdForUpdate(42)).thenReturn(user)
        val access = AdminAccessService(userRepository, authorizationStore = roles)
        val databaseFilter = JwtAuthenticationFilter(jwtService, userRepository, access, store, devTokenManager)

        val legacyToken = jwtService.issue(
            42, TokenType.ACCESS, 60, role = "SUPPORT", supportGrant = UUID.randomUUID(), adminSession = true,
        )
        val currentToken = jwtService.issue(
            42, TokenType.ACCESS, 60, role = "SUPPORT", adminSession = true, authVersion = 4L,
        )
        for (token in listOf(legacyToken, currentToken)) {
            val request = MockHttpServletRequest("PUT", "/admin/api/support-tickets/7").apply {
                addHeader("Authorization", "Bearer ${token.token}")
            }
            databaseFilter.doFilter(request, MockHttpServletResponse(), mock(FilterChain::class.java))
            if (token == legacyToken) assertNull(SecurityContextHolder.getContext().authentication)
        }

        val authentication = assertNotNull(SecurityContextHolder.getContext().authentication)
        assertEquals(42L, authentication.principal)
        assertEquals(4L, assertIs<JwtService.Claims>(authentication.details).authVersion)
        assertEquals(user, access.requireTicketStaff(42, forUpdate = true))
        `when`(roles.currentVersion(42)).thenReturn(6L)
        assertFailsWith<TokenInvalidException> { access.requireTicketStaff(42, forUpdate = true) }
        verifyNoInteractions(store)
    }
}
