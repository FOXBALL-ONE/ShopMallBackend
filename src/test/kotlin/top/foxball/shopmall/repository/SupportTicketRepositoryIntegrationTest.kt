package top.foxball.shopmall.repository

import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketMessage
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageAttachment
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageSender
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.SendSupportTicketMessageCommand
import top.foxball.shopmall.service.SupportTicketRequestProtection
import top.foxball.shopmall.service.UpdateSupportTicketCommand
import top.foxball.shopmall.service.impl.SupportTicketServiceImpl
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:support-ticket-repository;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    ],
)
@ActiveProfiles("test")
@Transactional
class SupportTicketRepositoryIntegrationTest {
    @Autowired
    private lateinit var supportTicketRepository: SupportTicketRepository

    @Autowired
    private lateinit var supportTicketMessageRepository: SupportTicketMessageRepository

    @Autowired
    private lateinit var supportTicketMessageAttachmentRepository: SupportTicketMessageAttachmentRepository

    @Autowired
    private lateinit var storedFileRepository: StoredFileRepository

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var entityManager: jakarta.persistence.EntityManager

    @Test
    fun `admin query includes tickets without orders and filters linked orders`() {
        val order = orderRepository.save(
            OrderEntity(
                orderNo = "ORD-SUPPORT-1",
                customerId = 7,
                shippingAddress = OrderShippingAddress(
                    name = "Test Customer",
                    phone = "+14155550123",
                    country = "US",
                    city = "Seattle",
                    address1 = "1 Main Street",
                ),
            ),
        )
        supportTicketRepository.save(
            SupportTicket(
                customerId = 7,
                serviceType = SupportServiceType.PRE_SALES,
                subject = "Question",
                content = "Can I change the color?",
            ),
        )
        supportTicketRepository.save(
            SupportTicket(
                customerId = 7,
                serviceType = SupportServiceType.AFTER_SALES,
                order = order,
                subject = "Order issue",
                content = "The package is delayed.",
            ),
        )
        supportTicketRepository.flush()

        val all = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 25),
        )
        val linked = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = "ORD-SUPPORT-1",
            pageable = PageRequest.of(0, 25),
        )

        assertEquals(2, all.totalElements)
        assertEquals(2, all.content.size)
        assertEquals(1, linked.totalElements)
        assertEquals(SupportServiceType.AFTER_SALES, linked.content.single().serviceType)
    }

    @Test
    fun `active queue and assignment predicates combine before pagination`() {
        val tickets = supportTicketRepository.saveAllAndFlush(
            listOf(
                SupportTicket(customerId = 7, subject = "Unassigned", content = "Question"),
                SupportTicket(customerId = 7, subject = "Mine", content = "Question", handledBy = 77, status = SupportTicketStatus.IN_PROGRESS),
                SupportTicket(customerId = 7, subject = "Theirs", content = "Question", handledBy = 78),
                SupportTicket(customerId = 7, subject = "Resolved", content = "Question", handledBy = 77, status = SupportTicketStatus.RESOLVED),
            ),
        )
        val visible = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = 7,
            orderNo = null,
            pageable = PageRequest.of(0, 1),
            activeOnly = true,
            includeAll = false,
            includeUnassigned = true,
            assigneeId = 77,
        )
        val unassigned = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = 7,
            orderNo = null,
            pageable = PageRequest.of(0, 10),
            activeOnly = true,
            includeAll = false,
            includeUnassigned = true,
        )

        assertEquals(2, visible.totalElements)
        assertEquals(tickets[1].id, visible.content.single().id)
        assertEquals(tickets[0].id, unassigned.content.single().id)
    }

    @Test
    fun `claimable queue includes released resolved tickets and excludes own and closed tickets before pagination`() {
        val tickets = supportTicketRepository.saveAllAndFlush(
            listOf(
                SupportTicket(customerId = 7, subject = "Open", content = "Question"),
                SupportTicket(customerId = 7, subject = "Released", content = "Question", status = SupportTicketStatus.RESOLVED),
                SupportTicket(customerId = 7, subject = "Closed", content = "Question", status = SupportTicketStatus.CLOSED),
                SupportTicket(customerId = 77, subject = "Own", content = "Question"),
                SupportTicket(customerId = 7, subject = "Assigned", content = "Question", handledBy = 78),
            ),
        )
        val claimable = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 1),
            includeAll = false,
            includeUnassigned = true,
            claimableOnly = true,
            excludedCustomerId = 77,
        )
        assertEquals(2L, claimable.totalElements)
        assertEquals(tickets[1].id, claimable.content.single().id)

        val activeClaimable = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 1),
            activeOnly = true,
            includeAll = false,
            includeUnassigned = true,
            claimableOnly = true,
            excludedCustomerId = 77,
        )
        assertEquals(1L, activeClaimable.totalElements)
        assertEquals(tickets[0].id, activeClaimable.content.single().id)

        val unassigned = supportTicketRepository.findAllForAdmin(
            status = SupportTicketStatus.CLOSED,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 1),
            includeAll = false,
            includeUnassigned = true,
        )
        assertEquals(tickets[2].id, unassigned.content.single().id)
    }

    @Test
    fun `cursor uses message id to break timestamp ties and excludes newer arrivals`() {
        val ticket = supportTicketRepository.saveAndFlush(
            SupportTicket(customerId = 7, subject = "Conversation", content = "Question"),
        )
        val ticketId = requireNotNull(ticket.id)
        val messages = supportTicketMessageRepository.saveAllAndFlush(
            (1..5).map { SupportTicketMessage(ticket = ticket, senderId = 7, content = "Message $it") },
        )
        val timestamp = Instant.parse("2026-08-04T12:00:00Z")
        entityManager.createQuery("update SupportTicketMessage m set m.createdAt = :createdAt where m.ticket.id = :ticketId")
            .setParameter("createdAt", timestamp)
            .setParameter("ticketId", ticketId)
            .executeUpdate()
        entityManager.clear()
        val anchorId = requireNotNull(messages[3].id)

        val older = supportTicketMessageRepository.findOlderMessages(ticketId, timestamp, anchorId, PageRequest.of(0, 2))
        val oldest = supportTicketMessageRepository.findOlderMessages(
            ticketId, timestamp, requireNotNull(messages[1].id), PageRequest.of(0, 2),
        )

        assertEquals(listOf(messages[2].id, messages[1].id), older.content.map { it.id })
        assertTrue(older.hasNext())
        assertEquals(listOf(messages[0].id), oldest.content.map { it.id })
        assertEquals(false, oldest.hasNext())
        assertEquals(5, supportTicketMessageRepository.countByTicket_Id(ticketId))
    }

    @Test
    fun `bulk clearing an assignee invalidates existing ticket versions`() {
        val ticket = supportTicketRepository.saveAndFlush(
            SupportTicket(customerId = 7, subject = "Assigned", content = "Question", handledBy = 77),
        )
        val oldVersion = requireNotNull(ticket.version)
        assertEquals(1, supportTicketRepository.clearHandledByIn(listOf(77)))
        entityManager.clear()

        val unassigned = supportTicketRepository.findById(requireNotNull(ticket.id)).orElseThrow()
        assertEquals(null, unassigned.handledBy)
        assertEquals(oldVersion + 1, unassigned.version)
    }

    @Test
    fun `customer follow up advances the persisted version even when the status and clock are unchanged`() {
        val ticket = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = 7,
                subject = "Conversation",
                content = "Question",
                handledBy = 99,
                status = SupportTicketStatus.IN_PROGRESS,
            ),
        )
        val ticketId = requireNotNull(ticket.id)
        val adminAccess = mock(AdminAccessService::class.java)
        val admin = User(id = 99, role = Role.ADMIN)
        `when`(adminAccess.requireTicketStaff(99, forUpdate = false)).thenReturn(admin)
        `when`(adminAccess.requireTicketStaff(99, forUpdate = true)).thenReturn(admin)
        val protection = mock(SupportTicketRequestProtection::class.java)
        `when`(protection.normalizeIdempotencyKey(anyString())).thenAnswer { it.getArgument(0) }
        `when`(protection.fingerprint(anyList(), anyList())).thenReturn("fingerprint")
        `when`(protection.acquire(anyString(), anyLong(), anyString(), anyString(), anyBoolean())).thenReturn(
            SupportTicketRequestProtection.Acquisition.Acquired(
                SupportTicketRequestProtection.Token("create", 7, "key-hash", "fingerprint"),
            ),
        )
        val service = SupportTicketServiceImpl(
            supportTicketRepository,
            supportTicketMessageRepository,
            supportTicketMessageAttachmentRepository,
            orderRepository,
            adminAccess,
            mock(FileService::class.java),
            protection,
            Clock.fixed(requireNotNull(ticket.updatedAt), ZoneOffset.UTC),
        )

        val baseline = requireNotNull(service.getAdmin(99, ticketId)).version
        service.sendCustomerMessage(7, ticketId, SendSupportTicketMessageCommand("More details", idempotencyKey = "follow-up"))
        entityManager.clear()
        val current = requireNotNull(service.getCustomer(7, ticketId))
        assertEquals(baseline + 1, current.version)
        assertEquals(SupportTicketStatus.IN_PROGRESS, current.status)
        assertEquals("More details", current.messages.single().content)

        assertFailsWith<ObjectOptimisticLockingFailureException> {
            service.updateByAdmin(
                99,
                ticketId,
                UpdateSupportTicketCommand(
                    status = SupportTicketStatus.RESOLVED,
                    idempotencyKey = "resolve-after-follow-up",
                    version = baseline,
                ),
            )
        }
        assertEquals(SupportTicketStatus.IN_PROGRESS, supportTicketRepository.findById(ticketId).orElseThrow().status)
    }

    @Test
    fun `ticket lists are ordered by latest activity rather than creation time`() {
        val first = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = 7,
                subject = "First ticket",
                content = "Created first but updated last.",
            ),
        )
        val second = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = 7,
                subject = "Second ticket",
                content = "Created second.",
            ),
        )
        entityManager.createNativeQuery("update support_tickets set updated_at = :updatedAt where id = :id")
            .setParameter("updatedAt", Timestamp.from(Instant.parse("2026-08-04T12:00:00Z")))
            .setParameter("id", requireNotNull(first.id))
            .executeUpdate()
        entityManager.createNativeQuery("update support_tickets set updated_at = :updatedAt where id = :id")
            .setParameter("updatedAt", Timestamp.from(Instant.parse("2026-08-04T11:00:00Z")))
            .setParameter("id", requireNotNull(second.id))
            .executeUpdate()
        entityManager.clear()

        val customerPage = supportTicketRepository.findAllForCustomer(
            customerId = 7,
            status = null,
            serviceType = null,
            priority = null,
            pageable = PageRequest.of(0, 25),
        )
        val adminPage = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 25),
        )

        assertEquals(first.id, customerPage.content.first().id)
        assertEquals(first.id, adminPage.content.first().id)
    }

    @Test
    fun `ticket queries eagerly load linked order for response mapping`() {
        val order = orderRepository.save(
            OrderEntity(
                orderNo = "ORD-SUPPORT-GRAPH",
                customerId = 7,
                shippingAddress = OrderShippingAddress(
                    name = "Test Customer",
                    phone = "+14155550123",
                    country = "US",
                    city = "Seattle",
                    address1 = "1 Main Street",
                ),
            ),
        )
        val ticket = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = 7,
                serviceType = SupportServiceType.AFTER_SALES,
                order = order,
                subject = "Linked order",
                content = "Verify eager loading.",
            ),
        )
        val ticketId = requireNotNull(ticket.id)
        val persistenceUnitUtil = entityManager.entityManagerFactory.persistenceUnitUtil
        entityManager.clear()

        val detail = requireNotNull(supportTicketRepository.findByIdAndCustomerId(ticketId, 7))
        assertTrue(persistenceUnitUtil.isLoaded(detail, "order"))
        entityManager.clear()

        val customerListItem = supportTicketRepository.findAllForCustomer(
            customerId = 7,
            status = null,
            serviceType = null,
            priority = null,
            pageable = PageRequest.of(0, 25),
        ).content.single()
        assertTrue(persistenceUnitUtil.isLoaded(customerListItem, "order"))
        entityManager.clear()

        val adminListItem = supportTicketRepository.findAllForAdmin(
            status = null,
            serviceType = null,
            priority = null,
            customerId = null,
            orderNo = null,
            pageable = PageRequest.of(0, 25),
        ).content.single()
        assertTrue(persistenceUnitUtil.isLoaded(adminListItem, "order"))
    }

    @Test
    fun `message query returns newest page first and persists file associations`() {
        val ticket = supportTicketRepository.save(
            SupportTicket(
                customerId = 7,
                serviceType = SupportServiceType.PRE_SALES,
                subject = "Question",
                content = "Can I change the color?",
            ),
        )
        val file = storedFile(ownerId = 7, name = "reference.png", sizeBytes = 20)
        val firstMessage = SupportTicketMessage(
            ticket = ticket,
            senderId = 7,
            senderType = SupportTicketMessageSender.CUSTOMER,
            content = "Here is a reference image.",
        )
        firstMessage.attachments += SupportTicketMessageAttachment(message = firstMessage, file = file)
        entityManager.persist(file)
        entityManager.persist(firstMessage)
        entityManager.flush()

        val latestMessage = SupportTicketMessage(
            ticket = ticket,
            senderId = 99,
            senderType = SupportTicketMessageSender.ADMIN,
            content = "We received the image.",
        )
        entityManager.persist(latestMessage)
        entityManager.flush()
        entityManager.clear()

        val messages = supportTicketMessageRepository
            .findAllByTicket_IdOrderByCreatedAtDescIdDesc(requireNotNull(ticket.id), PageRequest.of(0, 25))

        assertEquals(2, messages.totalElements)
        assertEquals(latestMessage.id, messages.content.first().id)
        val persistedFirst = messages.content.single { it.id == firstMessage.id }
        assertEquals(1, persistedFirst.attachments.size)
        assertEquals("reference.png", persistedFirst.attachments.single().file?.originalFilename)

        val attachmentId = requireNotNull(persistedFirst.attachments.single().id)
        val ticketId = requireNotNull(ticket.id)
        val unrelated = storedFile(ownerId = 7, name = "unattached.txt", sizeBytes = 10)
        entityManager.persist(unrelated)
        assertEquals(file.id, supportTicketMessageAttachmentRepository.findWithFileByIdAndTicketId(attachmentId, ticketId)?.file?.id)
        assertNull(supportTicketMessageAttachmentRepository.findWithFileByIdAndTicketId(attachmentId, ticketId + 1))
        val downloadable = storedFileRepository.findAllDownloadableByOwnerId(7, PageRequest.of(0, 1))
        assertEquals(1L, downloadable.totalElements)
        assertEquals(unrelated.id, downloadable.content.single().id)
    }

    @Test
    fun `attachment aggregate queries enforce ticket and customer quotas`() {
        val ticket = supportTicketRepository.save(
            SupportTicket(
                customerId = 7,
                subject = "Quota test",
                content = "Count all attachments.",
            ),
        )
        persistMessageWithAttachment(ticket, 7, SupportTicketMessageSender.CUSTOMER, "customer-1.txt", 10)
        persistMessageWithAttachment(ticket, 7, SupportTicketMessageSender.CUSTOMER, "customer-2.txt", 20)
        persistMessageWithAttachment(ticket, 99, SupportTicketMessageSender.ADMIN, "admin.txt", 30)
        entityManager.flush()
        entityManager.clear()
        val ticketId = requireNotNull(ticket.id)

        assertEquals(3, supportTicketMessageAttachmentRepository.countForTicket(ticketId))
        assertEquals(60, supportTicketMessageAttachmentRepository.totalBytesForTicket(ticketId))
        assertEquals(
            2,
            supportTicketMessageAttachmentRepository.countForSender(7, SupportTicketMessageSender.CUSTOMER),
        )
        assertEquals(
            30,
            supportTicketMessageAttachmentRepository.totalBytesForSender(7, SupportTicketMessageSender.CUSTOMER),
        )
        assertEquals(
            1,
            supportTicketMessageAttachmentRepository.countForSender(99, SupportTicketMessageSender.ADMIN),
        )
    }

    @Test
    fun `stale ticket update is rejected by optimistic locking`() {
        val saved = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = 7,
                serviceType = SupportServiceType.PRE_SALES,
                subject = "Concurrent update",
                content = "Verify ticket versioning.",
            ),
        )
        val ticketId = requireNotNull(saved.id)
        entityManager.detach(saved)
        val first = supportTicketRepository.findById(ticketId).orElseThrow()
        entityManager.detach(first)
        val stale = supportTicketRepository.findById(ticketId).orElseThrow()
        entityManager.detach(stale)

        first.subject = "Updated first"
        supportTicketRepository.saveAndFlush(first)
        entityManager.clear()
        stale.subject = "Stale update"

        assertFailsWith<ObjectOptimisticLockingFailureException> {
            supportTicketRepository.saveAndFlush(stale)
        }
    }

    private fun persistMessageWithAttachment(
        ticket: SupportTicket,
        senderId: Long,
        senderType: SupportTicketMessageSender,
        fileName: String,
        sizeBytes: Long,
    ) {
        val file = storedFile(senderId, fileName, sizeBytes)
        val message = SupportTicketMessage(
            ticket = ticket,
            senderId = senderId,
            senderType = senderType,
        )
        message.attachments += SupportTicketMessageAttachment(message = message, file = file)
        entityManager.persist(file)
        entityManager.persist(message)
    }

    private fun storedFile(ownerId: Long, name: String, sizeBytes: Long) = StoredFile(
        ownerId = ownerId,
        originalFilename = name,
        storedFilename = "$name-${UUID.randomUUID()}",
        relativePath = "2026/08/04/${UUID.randomUUID()}-$name",
        contentType = "text/plain",
        sizeBytes = sizeBytes,
        sha256 = "b".repeat(64),
    )
}
