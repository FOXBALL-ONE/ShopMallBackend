package top.foxball.shopmall.controller

import com.jayway.jsonpath.JsonPath
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminLogController
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.logging.ActiveLogFile
import top.foxball.shopmall.logging.HistoryContentPage
import top.foxball.shopmall.logging.HistoryFilePage
import top.foxball.shopmall.logging.LiveLogBatch
import top.foxball.shopmall.logging.LiveLogQuery
import top.foxball.shopmall.logging.LiveLogService
import top.foxball.shopmall.logging.LogHistoryService
import top.foxball.shopmall.logging.LogLevel
import top.foxball.shopmall.logging.LoggingProperties
import top.foxball.shopmall.logging.LoggingSettings
import top.foxball.shopmall.logging.LoggingSettingsService
import top.foxball.shopmall.logging.LoggingSettingsSource
import top.foxball.shopmall.logging.LoggingSettingsUpdateResult
import top.foxball.shopmall.logging.LoggingUnavailableException
import top.foxball.shopmall.logging.RuntimeLoggingManager
import top.foxball.shopmall.logging.RuntimeLoggingSnapshot
import top.foxball.shopmall.logging.RuntimeLoggingStatus
import top.foxball.shopmall.logging.UpdateLoggingSettingsCommand
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDate
import java.time.LocalDateTime

class AdminLogControllerTest {
    private lateinit var settingsService: LoggingSettingsService
    private lateinit var runtimeLoggingManager: RuntimeLoggingManager
    private lateinit var liveLogService: LiveLogService
    private lateinit var historyService: LogHistoryService
    private lateinit var adminAccessService: AdminAccessService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        settingsService = mock(LoggingSettingsService::class.java)
        runtimeLoggingManager = mock(RuntimeLoggingManager::class.java)
        liveLogService = mock(LiveLogService::class.java)
        historyService = mock(LogHistoryService::class.java)
        adminAccessService = mock(AdminAccessService::class.java)
        mockMvc = buildMockMvc()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    private fun buildMockMvc(): MockMvc {
        val properties = LoggingProperties(storagePath = "./build/test-logs", liveMaxWaitSeconds = 10)
        return MockMvcBuilders.standaloneSetup(
            AdminLogController(
                settingsService,
                runtimeLoggingManager,
                properties,
                liveLogService,
                historyService,
                ResponseBuilder(),
                adminAccessService,
            ),
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
    }

    @Test
    fun `local status reports disk and settings failures and recovery independently of settings reads`() {
        val healthy = snapshot()
        `when`(settingsService.getSettings(99L)).thenThrow(LoggingUnavailableException("Redis read failed"))
        `when`(runtimeLoggingManager.snapshot()).thenReturn(
            healthy.copy(
                status = RuntimeLoggingStatus.DEGRADED,
                lastError = "Redis read failed",
                activeFile = healthy.activeFile.copy(relativePath = null, sizeBytes = 0, lastError = "Disk unavailable"),
            ),
            healthy,
        )

        mockMvc.perform(get("/admin/api/logs/settings")).andExpect(status().isServiceUnavailable)
        mockMvc.perform(get("/admin/api/logs/status"))
            .andExpect(status().isOk)
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.runtime_status").value("DEGRADED"))
            .andExpect(jsonPath("$.data.runtime_error").value("Redis read failed"))
            .andExpect(jsonPath("$.data.last_file_error").value("Disk unavailable"))
            .andExpect(jsonPath("$.data.active_file").doesNotExist())

        mockMvc.perform(get("/admin/api/logs/status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.runtime_status").value("UP"))
            .andExpect(jsonPath("$.data.active_file_size_bytes").value(128))
            .andExpect(jsonPath("$.data.runtime_error").doesNotExist())
            .andExpect(jsonPath("$.data.last_file_error").doesNotExist())
        verify(settingsService).getSettings(99L)
    }

    @Test
    fun `local status still requires administrator access`() {
        doThrow(ForbiddenException("仅管理员可以执行此操作")).`when`(adminAccessService).requireAdmin(99L)

        mockMvc.perform(get("/admin/api/logs/status")).andExpect(status().isForbidden)
        verifyNoInteractions(settingsService, runtimeLoggingManager)
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `settings endpoint returns snake case runtime state`() {
        `when`(settingsService.getSettings(99L)).thenReturn(settings())
        `when`(runtimeLoggingManager.snapshot()).thenReturn(snapshot())

        mockMvc.perform(get("/admin/api/logs/settings"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.root_level").value("INFO"))
            .andExpect(jsonPath("$.data.settings_id").value(settings().settingsId))
            .andExpect(jsonPath("$.data.logger_overrides[0].logger_name").value("org.hibernate"))
            .andExpect(jsonPath("$.data.active_file").value("2026/08/08/example-0.log"))

        verify(settingsService).getSettings(99L)
    }

    @Test
    fun `settings endpoint keeps synchronization and file errors distinct`() {
        `when`(settingsService.getSettings(99L)).thenReturn(settings())
        val snapshot = snapshot()
        `when`(runtimeLoggingManager.snapshot()).thenReturn(snapshot.copy(
            status = RuntimeLoggingStatus.DEGRADED,
            lastError = "Unable to synchronize settings",
            activeFile = snapshot.activeFile.copy(lastError = "Unable to flush local file"),
        ))

        mockMvc.perform(get("/admin/api/logs/settings"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.runtime_status").value("DEGRADED"))
            .andExpect(jsonPath("$.data.runtime_error").value("Unable to synchronize settings"))
            .andExpect(jsonPath("$.data.last_file_error").value("Unable to flush local file"))
    }

    @Test
    fun `update returns version conflict without applying runtime settings`() {
        val command = UpdateLoggingSettingsCommand(
            rootLevel = "INFO",
            loggerOverrides = emptyList(),
            outputTemplate = LoggingProperties.DEFAULT_OUTPUT_TEMPLATE,
            expectedVersion = 2,
            expectedSettingsId = settings().settingsId,
        )
        `when`(settingsService.updateSettings(99L, command)).thenReturn(LoggingSettingsUpdateResult.Conflict(3))

        mockMvc.perform(
            put("/admin/api/logs/settings")
                .param("root_level", "INFO")
                .param("output_template", LoggingProperties.DEFAULT_OUTPUT_TEMPLATE)
                .param("expected_version", "2")
                .param("expected_settings_id", command.expectedSettingsId),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.data.actual_version").value(3))
        verifyNoInteractions(runtimeLoggingManager)
    }

    @Test
    fun `successful save reconciles from Redis and reports an equally numbered different generation as inactive`() {
        val settings = settings()
        val command = UpdateLoggingSettingsCommand("INFO", emptyList(), settings.outputTemplate, 2, settings.settingsId)
        `when`(settingsService.updateSettings(99L, command)).thenReturn(LoggingSettingsUpdateResult.Updated(settings))
        `when`(runtimeLoggingManager.snapshot()).thenReturn(snapshot().copy(effectiveSettingsId = "recreated"))

        mockMvc.perform(
            put("/admin/api/logs/settings")
                .param("root_level", "INFO")
                .param("output_template", settings.outputTemplate)
                .param("expected_version", "2")
                .param("expected_settings_id", command.expectedSettingsId),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.version").value(3))
            .andExpect(jsonPath("$.data.settings_id").value(settings.settingsId))
            .andExpect(jsonPath("$.data.effective_version").value(3))
            .andExpect(jsonPath("$.data.saved_settings_active").value(false))
        verify(runtimeLoggingManager).reconcile()
    }

    @Test
    fun `live endpoint is non-cacheable and passes the selected filters`() {
        val batch = LiveLogBatch("boot", false, false, 0, 1, 4, emptyList())
        runBlocking {
            `when`(liveLogService.poll(99L, LiveLogQuery(null, null, LogLevel.WARN, "top.", "slow", 100, 0)))
                .thenReturn(batch)
        }

        val asyncResult = mockMvc.perform(
            get("/admin/api/logs/live")
                .param("minimum_level", "WARN")
                .param("logger_prefix", "top.")
                .param("query", "slow")
                .param("limit", "100")
                .param("wait_seconds", "0"),
        )
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(asyncResult))
            .andExpect(status().isOk)
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.boot_id").value("boot"))

        runBlocking {
            verify(liveLogService).poll(99L, LiveLogQuery(null, null, LogLevel.WARN, "top.", "slow", 100, 0))
        }
    }

    @Test
    fun `omitted live wait uses the deployment maximum`() {
        val expectedQuery = LiveLogQuery(null, null, LogLevel.TRACE, null, null, 200, 10)
        val batch = LiveLogBatch("boot", false, false, 0, 1, 0, emptyList())
        runBlocking { `when`(liveLogService.poll(99L, expectedQuery)).thenReturn(batch) }

        val result = mockMvc.perform(get("/admin/api/logs/live"))
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk)
        runBlocking { verify(liveLogService).poll(99L, expectedQuery) }
    }

    @Test
    fun `history responses identify the serving process and acknowledge the applied file boundary`() {
        val date = LocalDate.of(2026, 8, 8)
        val fileTime = date.atTime(12, 0)
        val afterFile = "20260808T120000.000-2.log"
        val nextAfterFile = "20260808T120000.000-1.log"
        runBlocking {
            `when`(historyService.listDates(99L, null, null)).thenReturn(emptyList())
            `when`(historyService.listFiles(99L, date, 4, 1, afterFile))
                .thenReturn(HistoryFilePage(emptyList(), 5, nextAfterFile))
            `when`(historyService.listFiles(99L, date, 4, 1, null))
                .thenReturn(HistoryFilePage(emptyList(), 5, nextAfterFile))
            `when`(historyService.listFiles(99L, date, 5, 1, nextAfterFile))
                .thenReturn(HistoryFilePage(emptyList(), null, null))
            `when`(historyService.readContent(99L, date, fileTime, 2, null, true, null, 200))
                .thenReturn(HistoryContentPage(afterFile, 12, false, emptyList(), 12, true, truncatedTail = true))
        }

        val datesRequest = get("/admin/api/logs/history/dates")
        val datesResult = mockMvc.perform(datesRequest).andExpect(request().asyncStarted()).andReturn()
        val datesResponse = mockMvc.perform(asyncDispatch(datesResult)).andExpect(status().isOk).andReturn().response
        val source = JsonPath.read<String>(datesResponse.contentAsString, "$.data.history_source")

        for (boundary in listOf(null, afterFile)) {
            val request = get("/admin/api/logs/history/files")
                .param("date", date.toString())
                .param("cursor", "4")
                .param("limit", "1")
            if (boundary != null) request.param("after_file", boundary)
            val result = mockMvc.perform(request)
                .andExpect(request().asyncStarted())
                .andReturn()

            val response = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.history_source").value(source))
                .andExpect(jsonPath("$.data.next_cursor").isNumber)
                .andExpect(jsonPath("$.data.next_cursor").value(5))
                .andExpect(jsonPath("$.data.next_after_file").value(nextAfterFile))
            if (boundary == null) response.andExpect(jsonPath("$.data.applied_after_file").doesNotExist())
            else response.andExpect(jsonPath("$.data.applied_after_file").value(boundary))
        }

        val finalPage = mockMvc.perform(
            get("/admin/api/logs/history/files")
                .param("date", date.toString())
                .param("cursor", "5")
                .param("limit", "1")
                .param("after_file", nextAfterFile),
        ).andExpect(request().asyncStarted()).andReturn()
        mockMvc.perform(asyncDispatch(finalPage))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.history_source").value(source))
            .andExpect(jsonPath("$.data.applied_after_file").value(nextAfterFile))
            .andExpect(jsonPath("$.data.next_cursor").doesNotExist())

        val content = mockMvc.perform(
            get("/admin/api/logs/history/content")
                .param("date", date.toString())
                .param("file_time", fileTime.toString())
                .param("rotation_index", "2"),
        ).andExpect(request().asyncStarted()).andReturn()
        mockMvc.perform(asyncDispatch(content))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.history_source").value(source))
            .andExpect(jsonPath("$.data.filename").value(afterFile))
            .andExpect(jsonPath("$.data.truncated_tail").value(true))
            .andExpect(jsonPath("$.data.eof").value(true))

        val secondNode = buildMockMvc()
        val otherDates = secondNode.perform(datesRequest).andExpect(request().asyncStarted()).andReturn()
        val otherResponse = secondNode.perform(asyncDispatch(otherDates)).andExpect(status().isOk).andReturn().response
        assertNotEquals(source, JsonPath.read<String>(otherResponse.contentAsString, "$.data.history_source"))
    }

    private fun settings() = LoggingSettings(
        rootLevel = LogLevel.INFO,
        loggerLevels = mapOf("org.hibernate" to LogLevel.WARN),
        outputTemplate = LoggingProperties.DEFAULT_OUTPUT_TEMPLATE,
        version = 3,
        source = LoggingSettingsSource.REDIS,
        updatedAt = LocalDateTime.parse("2026-08-08T19:25:14.238"),
        updatedBy = 99,
        settingsId = "[REDACTED]-[REDACTED]-[REDACTED]-[REDACTED]-[REDACTED]",
    )

    private fun snapshot() = RuntimeLoggingSnapshot(
        effectiveVersion = 3,
        status = RuntimeLoggingStatus.UP,
        activeFile = ActiveLogFile(
            relativePath = "2026/08/08/example-0.log",
            sizeBytes = 128,
            fileTime = LocalDateTime.parse("2026-08-08T19:25:14.238"),
            rotationIndex = 0,
            lastWriteAt = null,
            lastError = null,
        ),
        lastError = null,
    )
}
