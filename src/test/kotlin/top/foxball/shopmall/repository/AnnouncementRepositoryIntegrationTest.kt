package top.foxball.shopmall.repository

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Announcement
import top.foxball.shopmall.entity.jdbc.AnnouncementAuditLog
import top.foxball.shopmall.entity.jdbc.AnnouncementUserState
import top.foxball.shopmall.service.AnnouncementService
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class AnnouncementRepositoryIntegrationTest {
    @Autowired
    private lateinit var announcementRepository: AnnouncementRepository

    @Autowired
    private lateinit var announcementUserStateRepository: AnnouncementUserStateRepository

    @Autowired
    private lateinit var announcementAuditLogRepository: AnnouncementAuditLogRepository

    @Autowired
    private lateinit var announcementService: AnnouncementService

    @Test
    fun `history pagination and details use publication evidence and preserve legacy terminal rows`() {
        val effectiveFrom = LocalDateTime.of(2026, 8, 11, 12, 0)
        fun notice(name: String, lifecycle: Announcement.Status, displayTime: LocalDateTime?) =
            announcement("publication-history $name", Announcement.Type.IMPORTANT, 90, effectiveFrom).apply {
                status = lifecycle
                publishedAt = displayTime
            }

        val expired = notice("activated schedule", Announcement.Status.EXPIRED, effectiveFrom.minusDays(1))
        val corrected = notice("published by edit", Announcement.Status.ARCHIVED, null)
        val immediate = notice("published immediately", Announcement.Status.OFFLINE, effectiveFrom.minusDays(1))
        val legacyExpired = notice("legacy expired", Announcement.Status.EXPIRED, effectiveFrom)
        val legacyOffline = notice("legacy offline", Announcement.Status.OFFLINE, effectiveFrom)
        val cancelled = notice("cancelled schedule", Announcement.Status.OFFLINE, effectiveFrom.plusHours(1))
        val archivedSchedule = notice("archived schedule", Announcement.Status.ARCHIVED, effectiveFrom)
        val privateNotice = notice("private", Announcement.Status.EXPIRED, effectiveFrom).apply { publicHistory = false }
        announcementRepository.saveAllAndFlush(
            listOf(expired, corrected, immediate, legacyExpired, legacyOffline, cancelled, archivedSchedule, privateNotice),
        )
        fun id(notice: Announcement) = requireNotNull(notice.id)
        announcementAuditLogRepository.saveAllAndFlush(
            listOf(
                AnnouncementAuditLog(
                    announcementId = id(expired),
                    action = AnnouncementAuditLog.Action.PUBLISHED,
                    afterSnapshot = """{"status":"SCHEDULED"}""",
                ),
                AnnouncementAuditLog(
                    announcementId = id(expired),
                    action = AnnouncementAuditLog.Action.SYSTEM_PUBLISHED,
                ),
                AnnouncementAuditLog(
                    announcementId = id(corrected),
                    action = AnnouncementAuditLog.Action.UPDATED,
                    beforeSnapshot = """{"status":"SCHEDULED"}""",
                    afterSnapshot = """{"status": "PUBLISHED"}""",
                ),
                AnnouncementAuditLog(
                    announcementId = id(immediate),
                    action = AnnouncementAuditLog.Action.PUBLISHED,
                    afterSnapshot = """{"status":"PUBLISHED"}""",
                ),
                AnnouncementAuditLog(
                    announcementId = id(cancelled),
                    action = AnnouncementAuditLog.Action.OFFLINE,
                    beforeSnapshot = """{"status":"SCHEDULED"}""",
                    afterSnapshot = """{"status":"OFFLINE"}""",
                ),
                AnnouncementAuditLog(
                    announcementId = id(archivedSchedule),
                    action = AnnouncementAuditLog.Action.PUBLISHED,
                    afterSnapshot = """{"title":"\"status\":\"PUBLISHED\"","status":"SCHEDULED"}""",
                ),
            ),
        )

        val query = AnnouncementService.HistoryQuery(size = 2, keyword = "publication-history")
        val pages = (0..2).map { page -> announcementService.historyForCustomer(null, query.copy(page = page)) }
        val visible = listOf(expired, corrected, immediate, legacyExpired, legacyOffline).map(::id).toSet()
        assertEquals(listOf(5L, 5L, 5L), pages.map { it.totalElements })
        assertEquals(visible, pages.flatMap { it.content.map { item -> id(item.announcement) } }.toSet())
        visible.forEach { assertNotNull(announcementService.getForCustomer(null, it)) }
        listOf(cancelled, archivedSchedule, privateNotice).forEach {
            assertNull(announcementService.getForCustomer(null, id(it)))
        }
    }

    @Test
    fun `auto show candidates use priority then preferred type weight`() {
        val currentTime = LocalDateTime.of(2026, 8, 11, 12, 0)
        val highPriorityPromotion = announcement(
            title = "High priority promotion",
            type = Announcement.Type.PROMOTION,
            priority = 100,
            effectiveFrom = currentTime.minusHours(4),
        )
        val general = announcement(
            title = "General",
            type = Announcement.Type.GENERAL,
            priority = 90,
            effectiveFrom = currentTime.minusHours(1),
        )
        val important = announcement(
            title = "Important",
            type = Announcement.Type.IMPORTANT,
            priority = 90,
            effectiveFrom = currentTime.minusHours(3),
        )
        val maintenance = announcement(
            title = "Maintenance",
            type = Announcement.Type.MAINTENANCE,
            priority = 90,
            effectiveFrom = currentTime.minusHours(2),
        )
        val disabled = announcement(
            title = "Disabled",
            type = Announcement.Type.MAINTENANCE,
            priority = 100,
            effectiveFrom = currentTime.minusHours(1),
        ).apply { autoShowEnabled = false }
        announcementRepository.saveAllAndFlush(
            listOf(general, important, maintenance, highPriorityPromotion, disabled),
        )

        val candidates = announcementRepository.findAutoShowCandidates(
            channel = Announcement.Channel.CUSTOMER_WEB,
            statuses = listOf(Announcement.Status.PUBLISHED),
            preferredTypes = listOf(Announcement.Type.MAINTENANCE, Announcement.Type.IMPORTANT),
            now = currentTime,
            pageable = PageRequest.of(0, 10),
        )

        assertEquals(
            listOf("High priority promotion", "Maintenance", "Important", "General"),
            candidates.map(Announcement::title),
        )
    }

    @Test
    fun `unread current query applies the limit after excluding read announcements`() {
        val currentTime = LocalDateTime.of(2026, 8, 11, 12, 0)
        val alreadyRead = announcement(
            title = "Already read",
            type = Announcement.Type.IMPORTANT,
            priority = 100,
            effectiveFrom = currentTime.minusHours(1),
        )
        val unread = announcement(
            title = "Unread",
            type = Announcement.Type.GENERAL,
            priority = 90,
            effectiveFrom = currentTime.minusHours(1),
        )
        announcementRepository.saveAllAndFlush(listOf(alreadyRead, unread))
        announcementUserStateRepository.saveAndFlush(
            AnnouncementUserState(
                announcementId = requireNotNull(alreadyRead.id),
                userId = 41,
                state = AnnouncementUserState.State.SEEN,
                firstSeenAt = currentTime.minusMinutes(10),
                lastSeenAt = currentTime.minusMinutes(10),
            ),
        )

        val items = announcementRepository.findCurrentUnreadForUser(
            channel = Announcement.Channel.CUSTOMER_WEB,
            statuses = listOf(Announcement.Status.PUBLISHED),
            now = currentTime,
            userId = 41,
            pageable = PageRequest.of(0, 1),
        )

        assertEquals(listOf("Unread"), items.map(Announcement::title))
    }

    private fun announcement(
        title: String,
        type: Announcement.Type,
        priority: Int,
        effectiveFrom: LocalDateTime,
    ) = Announcement(
        title = title,
        summary = "$title summary",
        content = "$title content",
        type = type,
        priority = priority,
        status = Announcement.Status.PUBLISHED,
        publicHistory = true,
        autoShowEnabled = true,
        autoShowMode = Announcement.AutoShowMode.EVERY_LOAD,
        effectiveFrom = effectiveFrom,
        effectiveUntil = effectiveFrom.plusDays(1),
        publishedAt = effectiveFrom.minusMinutes(5),
        createdBy = 99,
        updatedBy = 99,
    )
}
