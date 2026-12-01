package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.Order
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.authentication.JwtService
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.authentication.TokenType
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.SupportRoleException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.handler.UserStatusException
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AdminUserServiceImpl
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@DataJpaTest(properties = ["shopmall.support.role-source=database", "SUPPORT_STAFF_ACCOUNTS="])
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(
    AdminUserServiceImpl::class,
    AdminAccessService::class,
    SupportRoleAuthorizationService::class,
    SupportRoleAuthorizationStore::class,
    UserServiceImpl::class,
    CustomerReviewServiceImpl::class,
    SupportRoleAuthorizationIntegrationTest.Fixture::class,
)
class SupportRoleAuthorizationIntegrationTest @Autowired constructor(
    private val admins: AdminUserService,
    private val users: UserRepository,
    private val userService: UserService,
    private val tickets: SupportTicketRepository,
    private val entityManager: EntityManager,
    transactionManager: PlatformTransactionManager,
) {
    @MockitoBean
    private lateinit var loginTokenAuthentication: LoginTokenAuthentication

    @MockitoBean
    private lateinit var fileService: FileService

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    private val transactions = TransactionTemplate(transactionManager)

    @TestConfiguration(proxyBeanMethods = false)
    class Fixture {
        @Bean
        @Order(0)
        fun supportRoleSchema(jdbc: JdbcTemplate) = ApplicationRunner {
            jdbc.execute("alter table users add column if not exists auth_version bigint not null default 0")
            jdbc.execute(
                """
                create table if not exists support_role_audit (
                    actor_id bigint not null, user_id bigint not null, operation varchar(12) not null,
                    previous_role varchar(20) not null, role varchar(20) not null,
                    previous_enabled boolean not null, enabled boolean not null,
                    previous_status varchar(20) not null, status varchar(20) not null,
                    auth_version bigint not null, changed_at timestamp(6) not null, reason varchar(200),
                    released_ticket_count integer not null, primary key (user_id, auth_version)
                )
                """.trimIndent(),
            )
        }
    }

    @AfterEach
    fun clearSession() = SecurityContextHolder.clearContext()

    @Test
    fun `grant disable restore and revoke keep account identity and release only unclosed tickets`() {
        val adminId = createAccount(Role.ADMIN)
        val userId = createAccount()
        val otherId = createAccount()
        val original = users.findById(userId).orElseThrow()
        authenticate(adminId)

        val grant = admins.changeSupportRole(adminId, userId, true, 0, "  Team assignment  ")
        assertEquals(Role.SUPPORT, grant.role)
        assertEquals(1L, grant.authVersion)
        assertNotNull(grant.changedAt)
        val sameGrant = admins.changeSupportRole(adminId, userId, true, 1, null)
        assertNull(sameGrant.changedAt)
        assertEquals(1L, sameGrant.authVersion)
        val assigned = SupportTicketStatus.entries.associateWith { createTicket(otherId, userId, it) }
        val unrelated = createTicket(userId, otherId, SupportTicketStatus.OPEN)
        val granted = admins.get(adminId, userId)!!
        assertEquals(3L, granted.activeTicketCount)
        assertEquals("Team assignment", granted.lastSupportRoleChange?.reason)
        assertEquals(grant.changedAt, granted.lastSupportRoleChange?.changedAt)

        val disabled = admins.changeSupportAvailability(adminId, userId, false, 1)
        assertEquals(3, disabled.releasedTicketCount)
        assertEquals(Status.INACTIVE, disabled.status)
        assertEquals(false, disabled.enabled)
        val repeated = admins.changeSupportAvailability(adminId, userId, false, 2)
        assertNull(repeated.changedAt)
        assertEquals(0, repeated.releasedTicketCount)
        assertEquals(2L, repeated.authVersion)
        assigned.forEach { (status, id) ->
            val ticket = tickets.findById(id).orElseThrow()
            assertEquals(status, ticket.status)
            assertEquals(userId.takeIf { status == SupportTicketStatus.CLOSED }, ticket.handledBy)
            assertEquals(if (status == SupportTicketStatus.CLOSED) 0L else 1L, ticket.version)
        }
        assertEquals(otherId, tickets.findById(unrelated).orElseThrow().handledBy)
        assertEquals(granted.lastSupportRoleChange, admins.get(adminId, userId)?.lastSupportRoleChange)

        assertEquals(3L, admins.changeSupportAvailability(adminId, userId, true, 2).authVersion)
        createTicket(otherId, userId, SupportTicketStatus.RESOLVED)
        val revoked = admins.changeSupportRole(adminId, userId, false, 3, "  ")
        assertEquals(4L, revoked.authVersion)
        assertEquals(Role.CUSTOMER, revoked.role)
        assertEquals(1, revoked.releasedTicketCount)
        val detail = admins.get(adminId, userId)!!
        assertEquals(original.username, detail.user.username)
        assertEquals(original.email, detail.user.email)
        assertEquals(original.password, detail.user.password)
        assertEquals(Role.SUPPORT, detail.lastSupportRoleChange?.previousRole)
        assertNull(detail.lastSupportRoleChange?.reason)
        assertEquals(0L, detail.activeTicketCount)
        assertEquals(userId, admins.delete(adminId, userId))
        assertFailsWith<UserStatusException> { admins.purge(adminId, userId) }
        verifyNoInteractions(loginTokenAuthentication, fileService)
    }

    @Test
    fun `concurrent grants with the same version commit one change`() {
        val adminA = createAccount(Role.ADMIN)
        val adminB = createAccount(Role.ADMIN)
        val userId = createAccount()
        val start = CyclicBarrier(2)
        val results = Executors.newFixedThreadPool(2).use { executor ->
            listOf(adminA, adminB).map { adminId ->
                executor.submit<Result<SupportAccountChange>> {
                    try {
                        authenticate(adminId)
                        start.await(5, SECONDS)
                        runCatching { admins.changeSupportRole(adminId, userId, true, 0, null) }
                    } finally {
                        clearSession()
                    }
                }
            }.map { it.get(10, SECONDS) }
        }
        assertEquals(1, results.count { it.isSuccess })
        val error = results.single { it.isFailure }.exceptionOrNull() as SupportRoleException
        assertEquals(SupportRoleException.Error.AUTH_VERSION_CONFLICT, error.error)
        authenticate(adminA)
        assertEquals(1L, admins.get(adminA, userId)?.authVersion)
    }

    @Test
    fun `rollback preserves account version audit and ticket assignment`() {
        val adminId = createAccount(Role.ADMIN)
        val userId = createAccount()
        val customerId = createAccount()
        authenticate(adminId)
        admins.changeSupportRole(adminId, userId, true, 0, null)
        val ticketId = createTicket(customerId, userId, SupportTicketStatus.IN_PROGRESS)

        transactions.executeWithoutResult { transaction ->
            val change = admins.changeSupportRole(adminId, userId, false, 1, "Rolled back")
            assertEquals(1, change.releasedTicketCount)
            entityManager.flush()
            transaction.setRollbackOnly()
        }

        val detail = admins.get(adminId, userId)!!
        assertEquals(Role.SUPPORT, detail.user.role)
        assertEquals(1L, detail.authVersion)
        assertEquals(Role.SUPPORT, detail.lastSupportRoleChange?.role)
        assertEquals(userId, tickets.findById(ticketId).orElseThrow().handledBy)
        assertEquals(0L, tickets.findById(ticketId).orElseThrow().version)
        verifyNoInteractions(loginTokenAuthentication)
    }

    @Test
    fun `general batch changes are atomic and an administrator password reset advances the version`() {
        val adminId = createAccount(Role.ADMIN)
        val customerId = createAccount()
        val staffId = createAccount()
        authenticate(adminId)
        admins.changeSupportRole(adminId, staffId, true, 0, null)
        assertFailsWith<SupportRoleException> {
            admins.updateBatch(adminId, listOf(customerId, staffId), BatchUpdateAdminUsersCommand(enabled = false))
        }
        assertEquals(true, admins.get(adminId, customerId)?.user?.enabled)
        assertEquals(0L, admins.get(adminId, customerId)?.authVersion)
        assertFailsWith<SupportRoleException> { admins.delete(adminId, staffId) }
        admins.updateBatch(adminId, listOf(staffId), BatchUpdateAdminUsersCommand(marketingConsent = true))
        assertEquals(1L, admins.get(adminId, staffId)?.authVersion)

        `when`(passwordEncoder.encode("updated-password")).thenReturn("encoded-password")
        assertEquals(true, admins.updatePassword(adminId, staffId, "updated-password"))
        assertEquals(2L, admins.get(adminId, staffId)?.authVersion)
        val customer = admins.get(adminId, customerId)!!.user
        admins.update(
            adminId,
            customerId,
            UpdateAdminUserCommand(
                email = "changed-" + customer.email,
                username = customer.username,
                role = customer.role,
                enabled = customer.enabled,
                status = customer.status,
            ),
        )
        assertEquals(1L, admins.get(adminId, customerId)?.authVersion)
        verifyNoInteractions(loginTokenAuthentication)
    }

    @Test
    fun `saving a default address requires the current authorization version in database mode`() {
        val adminId = createAccount(Role.ADMIN)
        val customerId = createAccount()
        val address = DeliveryAddressItem(
            name = "Shop Customer", phone = "+12025550164", country = "US", city = "Austin", address1 = "1 Test Street",
        )
        authenticate(customerId, Role.CUSTOMER)
        val saved = assertNotNull(userService.saveDefaultDeliveryAddress(customerId, address))

        authenticate(adminId)
        `when`(passwordEncoder.encode("updated-password")).thenReturn("encoded-password")
        assertEquals(true, admins.updatePassword(adminId, customerId, "updated-password"))

        authenticate(customerId, Role.CUSTOMER)
        assertFailsWith<TokenInvalidException> {
            userService.saveDefaultDeliveryAddress(customerId, address.copy(address1 = "2 Test Street"))
        }
        assertEquals(listOf(saved.id), userService.getDeliveryAddresses(customerId)?.map { it.id })
        authenticate(customerId, Role.CUSTOMER, version = 1L)
        val current = assertNotNull(userService.saveDefaultDeliveryAddress(customerId, address.copy(address1 = "2 Test Street")))
        assertEquals(true, current.isDefault)
    }

    @Test
    fun `profile writes require the current authorization version in database mode`() {
        val adminId = createAccount(Role.ADMIN)
        val customerId = createAccount()
        authenticate(customerId, Role.CUSTOMER)
        assertEquals("Before", userService.updateProfile(customerId) { it.firstName = "Before" }?.firstName)

        authenticate(adminId)
        `when`(passwordEncoder.encode("forced-password")).thenReturn("forced-hash")
        assertEquals(true, admins.updatePassword(adminId, customerId, "forced-password"))

        authenticate(customerId, Role.CUSTOMER)
        assertFailsWith<TokenInvalidException> {
            userService.updateProfile(customerId) { it.firstName = "Stale" }
        }
        assertEquals("Before", users.findById(customerId).orElseThrow().firstName)
        authenticate(customerId, Role.CUSTOMER, version = 1)
        assertEquals("Current", userService.updateProfile(customerId) { it.firstName = "Current" }?.firstName)
    }

    @Test
    fun `authorization requires a current administrator session and rejects ineligible targets`() {
        val adminId = createAccount(Role.ADMIN)
        val customerId = createAccount()
        authenticate(customerId, Role.CUSTOMER)
        assertFailsWith<ForbiddenException> { admins.changeSupportRole(customerId, customerId, true, 0, null) }
        authenticate(adminId, version = 1L)
        assertFailsWith<TokenInvalidException> { admins.changeSupportRole(adminId, customerId, true, 0, null) }

        authenticate(adminId)
        val error = assertFailsWith<SupportRoleException> { admins.changeSupportRole(adminId, adminId, true, 0, null) }
        assertEquals(SupportRoleException.Error.SUPPORT_ACCOUNT_STATE_CONFLICT, error.error)
    }

    private fun createAccount(role: Role = Role.CUSTOMER): Long {
        val suffix = UUID.randomUUID().toString().take(8)
        val user = User(username = "user-$suffix", email = suffix + "@example.test", role = role, password = "fixture-encoded")
        return requireNotNull(users.saveAndFlush(user).id)
    }

    private fun createTicket(customerId: Long, ownerId: Long, status: SupportTicketStatus): Long = requireNotNull(
        tickets.saveAndFlush(
            SupportTicket(customerId = customerId, handledBy = ownerId, status = status, subject = "Question", content = "Details"),
        ).id,
    )

    private fun authenticate(userId: Long, role: Role = Role.ADMIN, version: Long = 0L) {
        val now = LocalDateTime.now()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(userId, null, "ROLE_${role.name}").apply {
            details = JwtService.Claims(userId, "fixture", TokenType.ACCESS, null, role.name, now, now.plusMinutes(10),
                adminSession = role != Role.CUSTOMER, authVersion = version)
        }
    }
}
