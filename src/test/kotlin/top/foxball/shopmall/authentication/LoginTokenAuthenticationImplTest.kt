package top.foxball.shopmall.authentication

import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.config.JwtProperties
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.RefreshTokenExpiredException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.handler.UsernameOrPasswordErrorException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.SupportRoleAuthorizationStore
import top.foxball.shopmall.shared.RefreshTokenStore
import java.util.Optional
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoginTokenAuthenticationImplTest {

    @Test
    fun `expired refresh token raises dedicated exception before session lookup`() {
        val jwtService = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val userRepository = mock(UserRepository::class.java)
        val store = mock(RefreshTokenStore::class.java)
        val authentication = LoginTokenAuthenticationImpl(
            jwtService = jwtService,
            jwtProperties = JwtProperties(),
            userRepository = userRepository,
            store = store,
            adminAccess = AdminAccessService(userRepository),
        )
        val refreshToken = jwtService.issue(
            userId = 42,
            type = TokenType.REFRESH,
            ttlSeconds = 1,
            familyId = "11111111-1111-1111-1111-111111111111",
        ).token
        Thread.sleep(1_100)

        val exception = assertFailsWith<RefreshTokenExpiredException> {
            authentication.refresh(refreshToken, "test-agent")
        }

        assertEquals("Refresh Token 已过期", exception.message)
        verifyNoInteractions(userRepository, store)
    }

    @Test
    fun `configured support grant binds access and refresh to the current enrollment`() {
        val jwtService = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val userRepository = mock(UserRepository::class.java)
        val store = mock(RefreshTokenStore::class.java)
        val user = User(id = 42)
        val grant = UUID.randomUUID()
        val enrolled = LoginTokenAuthenticationImpl(
            jwtService, JwtProperties(), userRepository, store, AdminAccessService(userRepository, "42:$grant"),
        )
        val unconfigured = LoginTokenAuthenticationImpl(
            jwtService, JwtProperties(), userRepository, store, AdminAccessService(userRepository),
        )
        val reenrolled = LoginTokenAuthenticationImpl(
            jwtService, JwtProperties(), userRepository, store, AdminAccessService(userRepository, "42:${UUID.randomUUID()}"),
        )
        val customerLogin = unconfigured.login(user, "browser")
        `when`(userRepository.findById(42)).thenReturn(Optional.of(user))

        enrolled.registerSupportGrants()
        verify(store).registerSupportGrant(42, grant)
        val version = UUID.randomUUID()
        `when`(store.sessionVersion(42)).thenReturn(version)
        val staffLogin = enrolled.login(user, "browser", adminSession = true)
        val access = requireNotNull(jwtService.verify(staffLogin.accessToken, TokenType.ACCESS))
        val refresh = requireNotNull(jwtService.verify(staffLogin.refreshJwt, TokenType.REFRESH))
        for (claims in listOf(access, refresh)) {
            assertEquals("SUPPORT", claims.role)
            assertEquals(grant, claims.supportGrant)
            assertEquals(version, claims.sessionVersion)
            assertEquals(true, claims.adminSession)
        }

        assertFailsWith<TokenInvalidException> { enrolled.refresh(customerLogin.refreshJwt, "browser") }
        assertFailsWith<TokenInvalidException> { unconfigured.refresh(customerLogin.refreshJwt, "browser") }
        assertFailsWith<TokenInvalidException> { unconfigured.refresh(staffLogin.refreshJwt, "browser", adminSession = true) }
        assertFailsWith<TokenInvalidException> { reenrolled.refresh(staffLogin.refreshJwt, "browser", adminSession = true) }
    }

    @Test
    fun `database refresh locks the account and rejects former role and version before rotation`() {
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val users = mock(UserRepository::class.java)
        val store = mock(RefreshTokenStore::class.java)
        val roles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(roles.databaseEnabled).thenReturn(true)
        val authentication = LoginTokenAuthenticationImpl(
            jwt, JwtProperties(), users, store, AdminAccessService(users, authorizationStore = roles),
        )
        val user = User(id = 42, role = Role.SUPPORT)
        `when`(users.findByIdForUpdate(42)).thenReturn(user)
        `when`(roles.currentVersion(42)).thenReturn(8L)
        val family = UUID.randomUUID().toString()
        val grant = UUID.randomUUID()
        val legacyStaff = jwt.issue(
            42, TokenType.REFRESH, 60, family, "SUPPORT", supportGrant = grant, adminSession = true,
        )
        val oldCustomer = jwt.issue(42, TokenType.REFRESH, 60, family, "CUSTOMER", authVersion = 5)
        val oldStaff = jwt.issue(
            42, TokenType.REFRESH, 60, family, "SUPPORT", adminSession = true, authVersion = 6,
        )
        val currentStaff = jwt.issue(
            42, TokenType.REFRESH, 60, family, "SUPPORT", adminSession = true, authVersion = 8,
        )
        authentication.registerSupportGrants()
        assertFailsWith<UsernameOrPasswordErrorException> { authentication.login(user, "browser", adminSession = false) }
        assertFailsWith<TokenInvalidException> { authentication.refresh(legacyStaff.token, "browser", adminSession = true) }
        assertFailsWith<TokenInvalidException> { authentication.refresh(oldCustomer.token, "browser", adminSession = false) }
        assertFailsWith<TokenInvalidException> { authentication.refresh(oldStaff.token, "browser", adminSession = true) }
        assertFailsWith<TokenInvalidException> { authentication.refresh(currentStaff.token, "browser", adminSession = false) }
        user.status = Status.INACTIVE
        assertFailsWith<TokenInvalidException> { authentication.refresh(currentStaff.token, "browser", adminSession = true) }
        user.status = Status.ACTIVE
        verifyNoInteractions(store)

        val login = authentication.login(user, "browser", adminSession = true)
        val loginRefresh = assertNotNull(jwt.verify(login.refreshJwt, TokenType.REFRESH))
        assertEquals(8L, loginRefresh.authVersion)
        `when`(store.decideRotation(anyString(), anyString(), anyLong()))
            .thenReturn(RefreshTokenStore.RotationVerdict.Rotate(60_000))
        val refreshed = authentication.refresh(login.refreshJwt, "browser", adminSession = true)

        val updatedAccess = assertNotNull(jwt.verify(refreshed.accessToken, TokenType.ACCESS))
        val updatedRefresh = assertNotNull(jwt.verify(refreshed.refreshJwt, TokenType.REFRESH))
        for (claims in listOf(updatedAccess, updatedRefresh)) {
            assertEquals("SUPPORT", claims.role)
            assertEquals(8L, claims.authVersion)
            assertEquals(true, claims.adminSession)
            assertNull(claims.supportGrant)
            assertNull(claims.sessionVersion)
        }
        assertEquals(loginRefresh.familyId, updatedRefresh.familyId)
        val signedIn = mockingDetails(store).invocations.single {
            it.method.name == "issueActive" && it.arguments[0] == loginRefresh.jti
        }
        assertEquals(listOf(42L, loginRefresh.familyId, "browser"), signedIn.arguments.slice(1..3))
        assertEquals(8L, signedIn.arguments[5])
        val locked = mockingDetails(users).invocations.last { it.method.name == "findByIdForUpdate" }
        val versionChecked = mockingDetails(roles).invocations.last { it.method.name == "currentVersion" }
        val rotated = mockingDetails(store).invocations.single { it.method.name == "decideRotation" }
        assertEquals(listOf(42L), locked.arguments.toList())
        assertEquals(listOf(42L), versionChecked.arguments.toList())
        assertEquals(listOf(loginRefresh.jti, updatedRefresh.jti), rotated.arguments.take(2))
        assertTrue(signedIn.sequenceNumber < locked.sequenceNumber)
        assertTrue(locked.sequenceNumber < versionChecked.sequenceNumber)
        assertTrue(versionChecked.sequenceNumber < rotated.sequenceNumber)
    }
}
