package top.foxball.shopmall.controller

import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.argThat
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.mock.web.MockPart
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.repository.SupportTicketMessageRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.shared.RefreshTokenStore
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FIRST_SUPPORT_ID = 1001L
private const val SECOND_SUPPORT_ID = 1002L
private const val FIRST_SUPPORT_GRANT = "6d4cf2f7-7ee9-4a5e-bf23-2b3581d76213"
private const val SECOND_SUPPORT_GRANT = "ae888481-ce0a-4b16-8cdd-63f7af5dde19"

@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:support_ticket_role_journey;MODE=PostgreSQL;DB_CLOSE_ON_EXIT=FALSE",
        "shopmall.support.role-source=environment",
        "SUPPORT_STAFF_ACCOUNTS=$FIRST_SUPPORT_ID:$FIRST_SUPPORT_GRANT,$SECOND_SUPPORT_ID:$SECOND_SUPPORT_GRANT",
        "shopmall.file.storage-path=./build/support-ticket-role-journey/storage",
        "shopmall.logging.storage-path=./build/support-ticket-role-journey/logs",
        "alipay.enabled=false",
    ],
)
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@MockitoBean(types = [LettuceConnectionFactory::class])
class SupportTicketRoleJourneyIntegrationTest @Autowired constructor(
    private val mvc: MockMvc,
    private val mapper: ObjectMapper,
    private val jdbc: JdbcTemplate,
    private val passwordEncoder: PasswordEncoder,
    private val users: UserRepository,
    private val tickets: SupportTicketRepository,
    private val messages: SupportTicketMessageRepository,
) {
    @MockitoBean
    private lateinit var redis: StringRedisTemplate

    @MockitoBean
    private lateinit var refreshTokens: RefreshTokenStore

    @Test
    fun `customer support and admin share a ticket journey with explicit ownership`() {
        // Every write in this journey uses a fresh key and stays under the rate limit.
        `when`(
            redis.execute<String>(
                argThat<RedisScript<String>> { it?.resultType == String::class.java },
                any<List<String>>(), any(), any(), any(),
            ),
        ).thenReturn("A")
        `when`(redis.execute<Long>(any(), any<List<String>>(), any(), any())).thenReturn(0L)
        `when`(
            redis.execute<Long>(
                argThat<RedisScript<Long>> { it?.resultType == Long::class.java },
                any<List<String>>(), any(), any(), any(),
            ),
        ).thenReturn(1L)

        jdbc.execute("ALTER TABLE users ALTER COLUMN id RESTART WITH $FIRST_SUPPORT_ID")
        val support = loginAs("journey-support", Role.CUSTOMER, "SUPPORT")
        val receivingSupport = loginAs("journey-receiving-support", Role.CUSTOMER, "SUPPORT")
        assertEquals(FIRST_SUPPORT_ID, support.id)
        assertEquals(SECOND_SUPPORT_ID, receivingSupport.id)
        val customer = loginAs("journey-customer", Role.CUSTOMER)
        val admin = loginAs("journey-admin", Role.ADMIN)

        val question = "How should I choose a size?"
        val ticketId = createTicket(customer, "Sizing guidance", question)
        val queuedId = createTicket(customer, "Fabric care", "How should I wash this item?")
        val customerDetail = "$CUSTOMER_TICKETS/$ticketId"
        val managementDetail = "$MANAGEMENT_TICKETS/$ticketId"
        val queue = setOf(ticketId, queuedId)

        mvc.perform(get(MANAGEMENT_TICKETS).header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isForbidden)
        mvc.perform(get(CUSTOMER_TICKETS).header(HttpHeaders.AUTHORIZATION, support.bearer))
            .andExpect(status().isForbidden)
        assertEquals(queue, managementTicketIds(support, customer.id, assignment = "CLAIMABLE", activeOnly = true))
        val historical = tickets.saveAndFlush(
            SupportTicket(customerId = support.id, subject = "Previous order", content = "Historical question"),
        )
        val historicalDetail = "$MANAGEMENT_TICKETS/${historical.id}"
        assertEquals(emptySet(), managementTicketIds(support, support.id, assignment = "CLAIMABLE"))
        mvc.perform(get(historicalDetail).header(HttpHeaders.AUTHORIZATION, support.bearer))
            .andExpect(status().isForbidden)
        mvc.perform(assignmentRequest(historicalDetail, support, requireNotNull(historical.version), support.id))
            .andExpect(status().isForbidden)
        mvc.perform(assignmentRequest(historicalDetail, admin, requireNotNull(historical.version), support.id))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.data.error").value("SUPPORT_TICKET_ASSIGNEE_INELIGIBLE"))
        val unassignedVersion = mvc.perform(
            get(managementDetail).header(HttpHeaders.AUTHORIZATION, support.bearer),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.customer_id").value(customer.id))
            .andExpect(jsonPath("$.data.content").value(question))
            .responseData().version()
        mvc.perform(messageRequest(managementDetail, support, "Please check our size chart."))
            .andExpect(status().isForbidden)
        mvc.perform(assignmentRequest(managementDetail, support, unassignedVersion, receivingSupport.id))
            .andExpect(status().isForbidden)

        mvc.perform(assignmentRequest(managementDetail, support, unassignedVersion, support.id))
            .andExpect(status().isOk)
        val claimed = managementTicket(managementDetail, support)
        assertEquals(support.id, claimed.path("handled_by").asLong())
        assertTrue(claimed.version() > unassignedVersion)
        assertEquals(setOf(ticketId), managementTicketIds(support, customer.id, assignment = "MINE"))
        assertEquals(setOf(queuedId), managementTicketIds(support, customer.id, assignment = "CLAIMABLE"))
        assertEquals(setOf(queuedId), managementTicketIds(receivingSupport, customer.id))
        assertEquals(queue, managementTicketIds(admin, customer.id))

        val reply = "Please compare your measurements with the product size chart."
        val attachmentText = "Size chart reference"
        val evidence = MockMultipartFile("files", "guide.txt", MediaType.TEXT_PLAIN_VALUE, attachmentText.toByteArray())
        val replyData = mvc.perform(messageRequest(managementDetail, support, reply, evidence))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.ticket_id").value(ticketId))
            .andExpect(jsonPath("$.data.sender_id").value(support.id))
            .andExpect(jsonPath("$.data.content").value(reply))
            .responseData()
        val replyId = replyData.path("id").asLong()
        val attachmentId = replyData.path("attachments").get(0).path("id").asLong()
        val customerDownload = "$customerDetail/attachments/$attachmentId/download"
        val managementDownload = "$managementDetail/attachments/$attachmentId/download"
        assertEquals(managementDownload, replyData.path("attachments").get(0).path("download_url").asText())
        mvc.perform(get(customerDetail).header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("IN_PROGRESS"))
            .andExpect(jsonPath("$.data.messages.length()").value(1))
            .andExpect(jsonPath("$.data.messages[0].id").value(replyId))
            .andExpect(jsonPath("$.data.messages[0].content").value(reply))
            .andExpect(jsonPath("$.data.messages[0].sender_id").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.messages[0].sender_username").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.messages[0].attachments[0].download_url").value(customerDownload))
        mvc.perform(get(customerDownload))
            .andExpect(status().isUnauthorized)
        mvc.perform(get(customerDownload).header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isOk)
            .andExpect(header().string("Cache-Control", "private, no-store"))
            .andExpect(content().string(attachmentText))
        listOf(customerDownload to customer.bearer, managementDownload to support.bearer).forEach { (download, bearer) ->
            mvc.perform(get(download).header(HttpHeaders.AUTHORIZATION, bearer).header(HttpHeaders.RANGE, "bytes=0-3"))
                .andExpect(status().isPartialContent)
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 0-3/${attachmentText.length}"))
                .andExpect(content().string("Size"))
            mvc.perform(get(download).header(HttpHeaders.AUTHORIZATION, bearer).header(HttpHeaders.RANGE, "bytes=100-110"))
                .andExpect(status().isRequestedRangeNotSatisfiable)
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes */${attachmentText.length}"))
                .andExpect(content().bytes(byteArrayOf()))
        }
        mvc.perform(get("$CUSTOMER_TICKETS/$queuedId/attachments/$attachmentId/download")
            .header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isNotFound)

        val followUp = "Thanks, my measurements match the medium size."
        val followUpId = mvc.perform(messageRequest(customerDetail, customer, followUp))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.ticket_id").value(ticketId))
            .andExpect(jsonPath("$.data.sender_type").value("CUSTOMER"))
            .andExpect(jsonPath("$.data.content").value(followUp))
            .responseData().path("id").asLong()
        val afterFollowUp = managementTicket(managementDetail, admin)
        assertEquals(support.id, afterFollowUp.path("handled_by").asLong())
        val thread = afterFollowUp.path("messages").associateBy { it.path("id").asLong() }
        assertEquals(setOf(replyId, followUpId), thread.keys)
        assertEquals(support.username, thread.getValue(replyId).path("sender_username").asText())
        assertEquals(customer.id, thread.getValue(followUpId).path("sender_id").asLong())
        assertEquals(followUp, thread.getValue(followUpId).path("content").asText())

        mvc.perform(assignmentRequest(managementDetail, admin, afterFollowUp.version(), 0L))
            .andExpect(status().isOk)
        assertNull(tickets.findById(ticketId).orElseThrow().handledBy)
        assertEquals(queue, managementTicketIds(support, customer.id, assignment = "CLAIMABLE"))
        mvc.perform(get(managementDownload).header(HttpHeaders.AUTHORIZATION, receivingSupport.bearer))
            .andExpect(status().isOk)
            .andExpect(content().string(attachmentText))
        val releasedVersion = managementTicket(managementDetail, admin).version()
        assertTrue(releasedVersion > afterFollowUp.version())

        mvc.perform(assignmentRequest(managementDetail, admin, releasedVersion, support.id))
            .andExpect(status().isOk)
        val assigned = managementTicket(managementDetail, admin)
        assertEquals(support.id, assigned.path("handled_by").asLong())
        assertTrue(assigned.version() > releasedVersion)

        mvc.perform(assignmentRequest(managementDetail, admin, assigned.version(), receivingSupport.id))
            .andExpect(status().isOk)
        val transferred = managementTicket(managementDetail, receivingSupport)
        assertEquals(receivingSupport.id, transferred.path("handled_by").asLong())
        assertTrue(transferred.version() > assigned.version())
        assertEquals(setOf(ticketId), managementTicketIds(receivingSupport, customer.id, assignment = "MINE"))
        assertEquals(emptySet(), managementTicketIds(support, customer.id, assignment = "MINE"))
        mvc.perform(get(managementDetail).header(HttpHeaders.AUTHORIZATION, support.bearer))
            .andExpect(status().isForbidden)
        mvc.perform(get(managementDownload).header(HttpHeaders.AUTHORIZATION, support.bearer))
            .andExpect(status().isForbidden)
        mvc.perform(get(managementDownload).header(HttpHeaders.AUTHORIZATION, receivingSupport.bearer))
            .andExpect(status().isOk)
            .andExpect(content().string(attachmentText))
        mvc.perform(messageRequest(managementDetail, support, "I can help with a second question."))
            .andExpect(status().isForbidden)
        mvc.perform(resolveRequest(managementDetail, support, transferred.version()))
            .andExpect(status().isForbidden)

        val adminReply = "The medium size is consistent with the measurements you provided."
        val adminReplyId = mvc.perform(messageRequest(managementDetail, admin, adminReply))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.sender_id").value(admin.id))
            .responseData().path("id").asLong()
        val beforeResolve = managementTicket(managementDetail, admin)
        assertEquals(receivingSupport.id, beforeResolve.path("handled_by").asLong())

        mvc.perform(resolveRequest(managementDetail, admin, assigned.version()))
            .andExpect(status().isConflict)
        val afterConflict = managementTicket(managementDetail, admin)
        assertEquals("IN_PROGRESS", afterConflict.path("status").asText())
        assertEquals(beforeResolve.version(), afterConflict.version())

        mvc.perform(resolveRequest(managementDetail, admin, beforeResolve.version()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("RESOLVED"))
            .andExpect(jsonPath("$.data.resolved_at").isString)
        val resolved = managementTicket(managementDetail, admin)
        assertTrue(resolved.version() > beforeResolve.version())
        assertEquals(receivingSupport.id, resolved.path("handled_by").asLong())
        assertEquals(setOf(queuedId), managementTicketIds(admin, customer.id, activeOnly = true))
        mvc.perform(get(customerDetail).header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("RESOLVED"))
            .andExpect(jsonPath("$.data.resolved_at").isString)

        mvc.perform(post("$customerDetail/close").header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(ticketId))
            .andExpect(jsonPath("$.data.status").value("CLOSED"))
            .andExpect(jsonPath("$.data.closed_at").isString)
        mvc.perform(get(customerDownload).header(HttpHeaders.AUTHORIZATION, customer.bearer))
            .andExpect(status().isOk)
            .andExpect(content().string(attachmentText))
        mvc.perform(
            get(CUSTOMER_TICKETS)
                .header(HttpHeaders.AUTHORIZATION, customer.bearer)
                .param("status", "CLOSED"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list.length()").value(1))
            .andExpect(jsonPath("$.data.list[0].id").value(ticketId))
        assertEquals(queue, managementTicketIds(admin, customer.id))
        assertEquals(setOf(queuedId), managementTicketIds(admin, customer.id, activeOnly = true))
        assertEquals(
            emptySet(),
            managementTicketIds(receivingSupport, customer.id, assignment = "MINE", activeOnly = true),
        )

        val persisted = tickets.findById(ticketId).orElseThrow()
        assertEquals(customer.id, persisted.customerId)
        assertEquals(receivingSupport.id, persisted.handledBy)
        assertEquals(SupportTicketStatus.CLOSED, persisted.status)
        assertTrue(assertNotNull(persisted.closedAt) >= assertNotNull(persisted.resolvedAt))
        assertEquals(listOf(replyId, followUpId, adminReplyId), messages.findIdsByTicketIdIn(listOf(ticketId)))
    }

    private fun loginAs(username: String, role: Role, expectedRole: String = role.name): Account {
        val password = "ticket-journey-test-password"
        val user = users.saveAndFlush(
            User(
                username = username,
                email = "$username@example.test",
                role = role,
                password = requireNotNull(passwordEncoder.encode(password)),
            ),
        )
        val id = requireNotNull(user.id)
        val sessionVersion = UUID.nameUUIDFromBytes("ticket-journey-session-$id".toByteArray())
        `when`(refreshTokens.sessionVersion(id)).thenReturn(sessionVersion)

        val loginPath = if (expectedRole == "CUSTOMER") "/api/auth/login" else "/admin/api/session/login"
        val login = mvc.perform(
            post(loginPath)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .formField("identifier", username)
                .formField("password", password),
        )
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.data.user_id").value(id))
            .andExpect(jsonPath("$.data.user_info.username").value(username))
            .andExpect(jsonPath("$.data.user_info.role").value(expectedRole))
            .andExpect(jsonPath("$.data.access_token").isString)
            .responseData()
        val expiresIn = login.path("expires_in")
        assertTrue(expiresIn.isIntegralNumber && expiresIn.asLong() > 0)
        val accessToken = login.path("access_token").asText()
        assertTrue(accessToken.isNotBlank())
        return Account(id, username, "Bearer $accessToken")
    }

    private fun createTicket(customer: Account, subject: String, content: String): Long {
        val ticket = mvc.perform(
            post(CUSTOMER_TICKETS)
                .header(HttpHeaders.AUTHORIZATION, customer.bearer)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .param("service_type", "PRE_SALES")
                .param("subject", subject)
                .param("content", content),
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.customer_id").value(customer.id))
            .andExpect(jsonPath("$.data.status").value("OPEN"))
            .responseData()
        return ticket.path("id").asLong().also { assertTrue(it > 0) }
    }

    private fun managementTicket(path: String, actor: Account): JsonNode =
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, actor.bearer))
            .andExpect(status().isOk)
            .responseData()

    private fun managementTicketIds(
        actor: Account,
        customerId: Long,
        assignment: String? = null,
        activeOnly: Boolean = false,
    ): Set<Long> {
        val request = get(MANAGEMENT_TICKETS)
            .header(HttpHeaders.AUTHORIZATION, actor.bearer)
            .param("customer_id", customerId.toString())
            .apply {
                assignment?.let { param("assignment", it) }
                if (activeOnly) param("active_only", "true")
            }
        val list = mvc.perform(request)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list").isArray)
            .responseData().path("list")
        return list.mapTo(mutableSetOf()) { it.path("id").asLong() }
    }

    private fun assignmentRequest(
        path: String,
        actor: Account,
        version: Long,
        assigneeId: Long,
    ): MockHttpServletRequestBuilder =
        put("$path/assignment")
            .header(HttpHeaders.AUTHORIZATION, actor.bearer)
            .param("version", version.toString())
            .param("assignee_id", assigneeId.toString())

    private fun resolveRequest(path: String, actor: Account, version: Long): MockHttpServletRequestBuilder =
        put(path)
            .header(HttpHeaders.AUTHORIZATION, actor.bearer)
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .param("version", version.toString())
            .param("status", "RESOLVED")

    private fun messageRequest(path: String, actor: Account, content: String, attachment: MockMultipartFile? = null) =
        multipart("$path/messages")
            .header(HttpHeaders.AUTHORIZATION, actor.bearer)
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .part(MockPart("content", content.toByteArray()).apply { headers.contentType = MediaType.TEXT_PLAIN })
            .apply { if (attachment != null) file(attachment) }

    private fun JsonNode.version(): Long {
        val version = path("version")
        assertTrue(version.isIntegralNumber && version.asLong() >= 0, "Expected a management ticket version: $this")
        return version.asLong()
    }

    private fun ResultActions.responseData(): JsonNode =
        mapper.readTree(andReturn().response.contentAsByteArray).path("data")

    private data class Account(val id: Long, val username: String, val bearer: String)

    private companion object {
        const val CUSTOMER_TICKETS = "/api/support-tickets"
        const val MANAGEMENT_TICKETS = "/admin/api/support-tickets"
    }
}
