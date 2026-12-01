package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.argThat
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.FileConfig
import top.foxball.shopmall.config.SupportTicketProperties
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageSender
import top.foxball.shopmall.entity.jdbc.SupportTicketPriority
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.SupportTicketRequestInProgressException
import top.foxball.shopmall.handler.SupportTicketResultUnknownException
import top.foxball.shopmall.handler.TokenInvalidException
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.SupportTicketMessageAttachmentRepository
import top.foxball.shopmall.repository.SupportTicketMessageRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.FileServiceImpl
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.SupportTicketServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@DataJpaTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:support-ticket-idempotency;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import(
    FileConfig::class,
    FileServiceImpl::class,
    CustomerReviewServiceImpl::class,
    AdminAccessService::class,
    SupportRoleAuthorizationStore::class,
    UserServiceImpl::class,
    SupportTicketRequestProtection::class,
    SupportTicketServiceImpl::class,
    SupportTicketIdempotencyRecoveryIntegrationTest.Fixture::class,
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SupportTicketIdempotencyRecoveryIntegrationTest @Autowired constructor(
    private val service: SupportTicketService,
    private val protection: SupportTicketRequestProtection,
    private val tickets: SupportTicketRepository,
    private val messages: SupportTicketMessageRepository,
    private val attachments: SupportTicketMessageAttachmentRepository,
    private val files: StoredFileRepository,
    private val outbox: OutboxEventRepository,
    private val users: UserRepository,
    private val accounts: UserService,
    private val clock: TestClock,
    private val properties: SupportTicketProperties,
    manager: PlatformTransactionManager,
) {
    @MockitoBean
    private lateinit var redis: StringRedisTemplate

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    @MockitoBean
    private lateinit var loginAuthentication: LoginTokenAuthentication

    private val transactions = TransactionTemplate(manager)

    @Test
    fun `account purge removes existing tickets and later writes reject the missing customer`() {
        val customerId = requireNotNull(createActor().id)
        reserveRequests()
        val created = service.create(customerId, creation())

        assertTrue(accounts.deleteUserById(customerId))
        assertTrue(accounts.purgeUserById(customerId))
        assertFalse(tickets.existsById(created.id))

        clearInvocations(redis)
        assertFailsWith<TokenInvalidException> { service.create(customerId, creation()) }
        assertTrue(tickets.findIdsByCustomerIdIn(listOf(customerId)).isEmpty())
        verifyNoInteractions(redis)
    }

    @Test
    fun `ownerless reservation blocks creation until expiry and any committed receipt takes precedence`() {
        val customerId = requireNotNull(createActor().id)
        reserveRequests()
        failRedisCompletion()
        doReturn("P", "C", "A", "P").`when`(redis).execute<String>(
            argThat { it?.resultType == String::class.java }, any<List<String>>(), any(), any(), any(),
        )
        val command = creation()

        assertFailsWith<SupportTicketRequestInProgressException> { service.create(customerId, command) }
        assertFailsWith<IdempotencyConflictException> {
            service.create(customerId, command.copy(subject = "Different question"))
        }
        assertTrue(tickets.findIdsByCustomerIdIn(listOf(customerId)).isEmpty())
        assertTrue(receipts(customerId).isEmpty())

        // Redis reports an available key after the legacy reservation has expired.
        val created = service.create(customerId, command)

        clearInvocations(redis)
        assertEquals(created.id, service.create(customerId, command).id)
        assertFailsWith<IdempotencyConflictException> {
            service.create(customerId, command.copy(subject = "Different question"))
        }
        verifyNoInteractions(redis)
        assertEquals(1, tickets.findIdsByCustomerIdIn(listOf(customerId)).size)
        assertEquals(1, receipts(customerId).size)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `customer receipt-only retries recover creation and reply without writing again after receipt expiry`() {
        val customerId = requireNotNull(createActor().id)
        reserveRequests()
        failRedisCompletion()
        val command = creation()
        val ticket = service.create(customerId, command)
        val reply = SendSupportTicketMessageCommand(
            content = "Additional details",
            files = listOf(MockMultipartFile("files", "detail.txt", "text/plain", "Reference details".toByteArray())),
            idempotencyKey = "customer-receipt-only-reply",
        )
        val message = assertNotNull(service.sendCustomerMessage(customerId, ticket.id, reply))
        val createReplay = command.copy(replayOnly = true)
        val replyReplay = reply.copy(replayOnly = true)
        clearInvocations(redis)
        assertEquals(ticket.id, service.create(customerId, createReplay).id)
        assertEquals(message.id, service.sendCustomerMessage(customerId, ticket.id, replyReplay)?.id)
        verifyNoInteractions(redis)

        val cache = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(cache)
        val previousTime = clock.current
        try {
            clock.current = previousTime.plusSeconds(properties.idempotencyTtlSeconds)
            assertFailsWith<SupportTicketResultUnknownException> { service.create(customerId, createReplay) }
            assertFailsWith<SupportTicketResultUnknownException> {
                service.sendCustomerMessage(customerId, ticket.id, replyReplay)
            }
            verify(redis, never()).execute<String>(any(), any<List<String>>(), any(), any(), any())
            assertEquals(listOf(ticket.id), tickets.findIdsByCustomerIdIn(listOf(customerId)))
            assertEquals(1L, messages.countByTicket_Id(ticket.id))
            assertEquals(1L, attachments.countForTicket(ticket.id))
            assertEquals(2, receipts(customerId).size)
        } finally {
            clock.current = previousTime
        }
    }

    @Test
    fun `rollback releases an adopted owner and removes attachment bytes and receipt before retry`() {
        val customerId = requireNotNull(createActor().id)
        reserveRequests()
        failRedisCompletion()
        val ticket = service.create(customerId, creation())
        val reply = SendSupportTicketMessageCommand(
            files = listOf(MockMultipartFile("files", "detail.txt", "text/plain", "Ticket attachment".toByteArray())),
            idempotencyKey = "retry-ticket-message",
        )
        val previousOwner = "4d0e5f13-c8f6-4355-a61a-5cbbae016924"
        val fingerprint = protection.fingerprint(
            listOf(ticket.id.toString(), SupportTicketMessageSender.CUSTOMER.name, reply.content),
            reply.files,
        )
        val previousValue = "P:$fingerprint:$previousOwner"
        var adoptedValue: String? = null
        doReturn("P:$previousOwner", "A").`when`(redis).execute<String>(
            argThat { it?.resultType == String::class.java }, any<List<String>>(), any(), any(), any(),
        )
        doAnswer {
            adoptedValue = it.getArgument<String>(3)
            1L
        }.`when`(redis).execute<Long>(any(), any<List<String>>(), eq(previousValue), any(), eq("900"))
        val (rolledBackFileId, rolledBackPath) = requireNotNull(transactions.execute { status ->
            val sent = assertNotNull(service.sendCustomerMessage(customerId, ticket.id, reply))
            val upload = files.findById(sent.attachments.single().fileId).orElseThrow()
            val path = requireNotNull(storageRoot).resolve(upload.relativePath)
            assertTrue(Files.isRegularFile(path))
            assertEquals(2, receipts(customerId).size)
            status.setRollbackOnly()
            upload.id to path
        })
        val owner = assertNotNull(adoptedValue)
        assertTrue(owner.startsWith("P:$fingerprint:"))
        assertTrue(owner != previousValue)
        verify(redis).execute<Long>(any(), any<List<String>>(), eq(owner))
        assertEquals(1, receipts(customerId).size)
        assertFalse(files.existsById(rolledBackFileId))
        assertFalse(Files.exists(rolledBackPath))
        assertEquals(0L, messages.countByTicket_Id(ticket.id))
        assertEquals(0L, attachments.countForTicket(ticket.id))

        val saved = assertNotNull(service.sendCustomerMessage(customerId, ticket.id, reply))
        clearInvocations(redis)
        val replay = assertNotNull(service.sendCustomerMessage(customerId, ticket.id, reply))
        assertEquals(saved.id, replay.id)
        assertEquals(saved.attachments.single().fileId, replay.attachments.single().fileId)
        verifyNoInteractions(redis)
        assertEquals(1L, messages.countByTicket_Id(ticket.id))
        assertEquals(1L, attachments.countForTicket(ticket.id))
        assertEquals(2, receipts(customerId).size)
        val attachment = assertNotNull(service.downloadCustomerAttachment(customerId, ticket.id, saved.attachments.single().id))
        assertEquals("Ticket attachment", attachment.resource.inputStream.bufferedReader().use { it.readText() })
    }

    @Test
    fun `legacy administration update can replay with its submitted version after Redis completion was rejected`() {
        val customerId = requireNotNull(createActor().id)
        val admin = createActor(Role.ADMIN)
        val adminId = requireNotNull(admin.id)
        reserveRequests()
        `when`(redis.execute<Long>(argThat { it?.resultType != String::class.java }, any<List<String>>(), any(), any(), any()))
            .thenReturn(0L)
        val ticket = service.create(customerId, creation())
        val update = UpdateSupportTicketCommand(
            priority = SupportTicketPriority.HIGH,
            reply = "Confirmed.",
            idempotencyKey = "retry-admin-update",
            version = ticket.version,
        )
        val saved = assertNotNull(service.updateByAdmin(adminId, ticket.id, update))

        clearInvocations(redis)
        assertEquals(saved.version, service.updateByAdmin(adminId, ticket.id, update)?.version)
        verifyNoInteractions(redis)
        assertEquals(1L, messages.countByTicket_Id(ticket.id))
        assertEquals(1, receipts(adminId).size)
    }

    @Test
    fun `receipt cleanup honors the support retention window and leaves later receipts and unrelated events`() {
        val earlyActor = requireNotNull(createActor().id)
        val laterActor = requireNotNull(createActor().id)
        reserveRequests()
        failRedisCompletion()
        service.create(earlyActor, creation())
        val start = clock.current
        try {
            clock.current = start.plusSeconds(properties.idempotencyTtlSeconds - 1)
            service.create(laterActor, creation())
            transactions.executeWithoutResult {
                outbox.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, start.plusSeconds(1))
            }
            assertEquals(1, receipts(earlyActor).size)

            val unrelated = outbox.saveAndFlush(
                OutboxEvent(
                    aggregateType = "ORDER",
                    aggregateId = earlyActor,
                    eventType = "TEST_SIGNAL",
                    status = OutboxEvent.Status.ACKNOWLEDGED,
                    acknowledgedAt = start,
                ),
            )
            clock.current = start.plusSeconds(properties.idempotencyTtlSeconds)
            protection.cleanExpiredReceipts()
            assertTrue(receipts(earlyActor).isEmpty())
            assertEquals(1, receipts(laterActor).size)
            assertTrue(outbox.existsById(requireNotNull(unrelated.id)))
        } finally {
            clock.current = start
        }
    }

    private fun reserveRequests() {
        `when`(redis.execute<String>(argThat { it?.resultType == String::class.java }, any<List<String>>(), any(), any(), any()))
            .thenReturn("A")
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any())).thenReturn(0L)
        `when`(redis.execute<Long>(any(), any<List<String>>(), any())).thenReturn(1L)
    }

    private fun failRedisCompletion() {
        `when`(redis.execute<Long>(argThat { it?.resultType != String::class.java }, any<List<String>>(), any(), any(), any()))
            .thenThrow(RedisConnectionFailureException("Test failure of committed result storage"))
    }

    private fun createActor(role: Role = Role.CUSTOMER): User {
        val suffix = UUID.randomUUID().toString().take(8)
        return users.saveAndFlush(User(username = "ticket-$suffix", email = "$suffix@example.test", role = role))
    }

    private fun creation() = CreateSupportTicketCommand(
        serviceType = SupportServiceType.PRE_SALES,
        subject = "Product question",
        content = "Please confirm the size chart.",
        idempotencyKey = "retry-ticket-create",
    )

    private fun receipts(actorId: Long) =
        outbox.findAllByAggregateTypeAndAggregateIdAndEventType("SUPPORT_TICKET", actorId, "SUPPORT_TICKET_REQUEST_COMMITTED")

    @TestConfiguration(proxyBeanMethods = false)
    class Fixture {
        @Bean
        fun testClock() = TestClock()

        @Bean
        fun supportProperties() = SupportTicketProperties()
    }

    class TestClock : Clock() {
        var current: Instant = Instant.parse("2026-11-29T00:00:00Z")

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = Clock.fixed(current, zone)

        override fun instant(): Instant = current
    }

    companion object {
        @JvmField
        @TempDir
        var storageRoot: Path? = null

        @JvmStatic
        @DynamicPropertySource
        fun storageProperties(registry: DynamicPropertyRegistry) {
            registry.add("shopmall.file.storage-path") { requireNotNull(storageRoot).toString() }
        }
    }
}
