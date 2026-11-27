package top.foxball.shopmall.service

import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import top.foxball.shopmall.authentication.JwtService
import top.foxball.shopmall.authentication.TokenType
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.repository.UserRepository
import java.util.Optional
import java.util.UUID

class AdminAccessServiceTest {
    @Test
    fun `admin and customer routes enforce their respective roles`() {
        val userRepository = mock(UserRepository::class.java)
        val accessService = AdminAccessService(userRepository)
        `when`(userRepository.findById(1)).thenReturn(Optional.of(User(role = Role.ADMIN)))
        `when`(userRepository.findById(2)).thenReturn(Optional.of(User(role = Role.CUSTOMER)))

        accessService.requireAdmin(1)
        accessService.requireCustomer(2)
        assertFailsWith<ForbiddenException> { accessService.requireAdmin(2) }
        assertFailsWith<ForbiddenException> { accessService.requireCustomer(1) }
    }

    @Test
    fun `customer update check locks customer and rejects non customer users`() {
        val userRepository = mock(UserRepository::class.java)
        val accessService = AdminAccessService(userRepository)
        `when`(userRepository.findByIdForUpdate(2)).thenReturn(User(role = Role.CUSTOMER))
        `when`(userRepository.findByIdForUpdate(1)).thenReturn(User(role = Role.ADMIN))
        `when`(userRepository.findByIdForUpdate(3)).thenReturn(null)

        accessService.requireCustomerForUpdate(2)
        verify(userRepository).findByIdForUpdate(2)

        val adminException = assertFailsWith<ForbiddenException> {
            accessService.requireCustomerForUpdate(1)
        }
        val missingUserException = assertFailsWith<ForbiddenException> {
            accessService.requireCustomerForUpdate(3)
        }

        kotlin.test.assertEquals("仅普通客户可以执行此操作", adminException.message)
        kotlin.test.assertEquals("仅普通客户可以执行此操作", missingUserException.message)
    }

    @Test
    fun `disabled or deleted administrator cannot retain backend access`() {
        val userRepository = mock(UserRepository::class.java)
        val accessService = AdminAccessService(userRepository)
        `when`(userRepository.findById(1)).thenReturn(
            Optional.of(User(role = Role.ADMIN, enabled = false, status = Status.INACTIVE)),
        )
        `when`(userRepository.findById(2)).thenReturn(
            Optional.of(User(role = Role.ADMIN, enabled = false, status = Status.DELETED)),
        )

        assertFailsWith<ForbiddenException> { accessService.requireAdmin(1) }
        assertFailsWith<ForbiddenException> { accessService.requireAdmin(2) }
    }

    @Test
    fun `ticket staff selection contains active administrators and configured customer accounts only`() {
        val userRepository = mock(UserRepository::class.java)
        val access = AdminAccessService(
            userRepository,
            "2:4e961a0a-1f09-4a32-8e2b-851f253dc270,3:66e2518d-d6c1-41dd-b38b-7b4cc2a73ee4," +
                "4:358901de-53a6-4efc-a15e-fb8180c51b3b",
        )
        val admin = User(id = 1, role = Role.ADMIN)
        val staff = User(id = 2, role = Role.CUSTOMER)
        val inactiveStaff = User(id = 3, status = Status.INACTIVE)
        val conflictingAdmin = User(id = 4, role = Role.ADMIN)
        val customer = User(id = 5)
        for (user in listOf(admin, staff, inactiveStaff, conflictingAdmin, customer)) {
            `when`(userRepository.findById(requireNotNull(user.id))).thenReturn(Optional.of(user))
        }
        `when`(userRepository.findByIdForUpdate(2)).thenReturn(staff)
        `when`(userRepository.findAllByEnabledTrueAndStatusAndRole(Status.ACTIVE, Role.ADMIN))
            .thenReturn(listOf(admin, conflictingAdmin))
        `when`(userRepository.findAllById(setOf(2L, 3L, 4L))).thenReturn(listOf(staff, inactiveStaff, conflictingAdmin))

        assertTrue(access.isSupportStaff(staff))
        assertFalse(access.isSupportStaff(inactiveStaff))
        assertFalse(access.isSupportStaff(conflictingAdmin))
        assertFalse(AdminAccessService(userRepository).isSupportStaff(staff))
        assertEquals(staff, access.requireTicketStaff(2, forUpdate = true))
        assertEquals(listOf(admin, staff), access.listAssignableTicketStaff())
        assertFailsWith<ForbiddenException> { access.requireCustomer(2) }
        assertFailsWith<ForbiddenException> { access.requireAdmin(2) }
        assertFailsWith<ForbiddenException> { access.requireAdmin(4) }
        assertFailsWith<ForbiddenException> { access.requireTicketStaff(5) }
    }

    @Test
    fun `database mode refuses a legacy list and environment mode cannot authorize a persisted support account`() {
        val users = mock(UserRepository::class.java)
        val databaseRoles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(databaseRoles.databaseEnabled).thenReturn(true)
        val list = "42:${UUID.randomUUID()}"
        assertFailsWith<IllegalArgumentException> {
            AdminAccessService(users, list, databaseRoles)
        }
        val user = User(id = 42, role = Role.SUPPORT)
        assertNull(AdminAccessService(users, list).sessionRole(user))
        assertNull(AdminAccessService(users).sessionRole(user))
        assertEquals("SUPPORT", AdminAccessService(users, authorizationStore = databaseRoles).sessionRole(user))
    }

    @Test
    fun `locked customer ticket write rejects a formerly valid session even after customer role returns`() {
        val users = mock(UserRepository::class.java)
        val databaseRoles = mock(SupportRoleAuthorizationStore::class.java)
        `when`(databaseRoles.databaseEnabled).thenReturn(true)
        val customer = User(id = 42, role = Role.CUSTOMER)
        val access = AdminAccessService(users, authorizationStore = databaseRoles)
        AdminAccessService(users).requireCustomerForWrite(42)
        verifyNoInteractions(users)

        `when`(users.findByIdForUpdate(42)).thenReturn(customer)
        `when`(databaseRoles.currentVersion(42)).thenReturn(2L)
        val jwt = JwtService("test-secret-with-at-least-thirty-two-bytes")
        val issued = jwt.issue(42, TokenType.ACCESS, 60, role = "CUSTOMER", authVersion = 2L)
        val claims = requireNotNull(jwt.verify(issued.token, TokenType.ACCESS))
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(
            42L, null, listOf(SimpleGrantedAuthority("ROLE_CUSTOMER")),
        ).apply { details = claims }
        try {
            access.requireCustomerForWrite(42)
            `when`(databaseRoles.currentVersion(42)).thenReturn(4L)
            assertFailsWith<TokenInvalidException> { access.requireCustomerForWrite(42) }
        } finally {
            SecurityContextHolder.clearContext()
        }
    }
}
