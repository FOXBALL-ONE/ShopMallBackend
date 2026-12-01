package top.foxball.shopmall.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.HashOperations
import org.springframework.data.redis.core.StringRedisTemplate
import top.foxball.shopmall.service.AdminAccessService
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@Isolated("Uses the process-wide Logback logger context")
class RuntimeLoggingManagerTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `removing a logger overridden twice restores inheritance`() {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val logger = context.getLogger("logging.test.inheritedLogger")
        val originalLevel = logger.level
        try {
            logger.level = null
            withRuntimeManager { runtime, settingsService ->
                `when`(settingsService.getSettings()).thenReturn(
                    settings(1, mapOf(logger.name to LogLevel.DEBUG)),
                    settings(2, mapOf(logger.name to LogLevel.ERROR)),
                    settings(3),
                )
                repeat(3) { runtime.reconcile() }

                assertEquals(Level.INFO, logger.effectiveLevel)
                assertNull(logger.level)
            }
        } finally {
            logger.level = originalLevel
        }
    }

    @Test
    fun `Redis outage keeps the applied configuration and a successful read clears degradation`() =
        withRuntimeManager { runtime, settingsService ->
            val applied = settings(1)
            `when`(settingsService.getSettings())
                .thenReturn(applied)
                .thenThrow(LoggingUnavailableException("Redis unavailable in fixture"))
                .thenReturn(applied)
            assertEquals(RuntimeLoggingStatus.UNKNOWN, runtime.snapshot().status)
            runtime.reconcile()

            runtime.reconcile()
            assertEquals(RuntimeLoggingStatus.DEGRADED, runtime.snapshot().status)
            assertEquals(applied, runtime.currentSettings())

            runtime.reconcile()
            assertEquals(RuntimeLoggingStatus.UP, runtime.snapshot().status)
            assertNull(runtime.snapshot().lastError)
            assertEquals(applied, runtime.currentSettings())
        }

    @Test
    fun `a missing hash and its first saved configuration are each read in one operation`() {
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val hash = mock(HashOperations::class.java) as HashOperations<String, String, String>
        `when`(redis.opsForHash<String, String>()).thenReturn(hash)
        val key = LoggingSettingsService.SETTINGS_KEY
        val saved = settings(1).copy(rootLevel = LogLevel.WARN)
        val savedFields = mapOf(
            "root_level" to saved.rootLevel.name,
            "logger_levels" to "{}",
            "output_template" to saved.outputTemplate,
            "settings_id" to saved.settingsId,
            "version" to saved.version.toString(),
            "updated_at" to saved.updatedAt.toString(),
            "updated_by" to saved.updatedBy.toString(),
        )
        `when`(hash.entries(key)).thenReturn(emptyMap(), savedFields, mapOf("unknown" to "incomplete"))
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = LoggingSettingsService(
            redis, properties, mock(AdminAccessService::class.java), ObjectMapper(), LoggingMetrics(SimpleMeterRegistry()),
        )

        val defaults = service.getSettings()
        assertEquals(LoggingSettingsSource.DEFAULT, defaults.source)
        assertEquals(0L, defaults.version)
        assertEquals(LogLevel.INFO, defaults.rootLevel)
        assertEquals(properties.defaultOutputTemplate, defaults.outputTemplate)
        assertEquals(saved, service.getSettings())
        assertFailsWith<LoggingUnavailableException> { service.getSettings() }
        verify(redis, times(3)).opsForHash<String, String>()
        verify(hash, times(3)).entries(key)
        verifyNoMoreInteractions(redis, hash)
    }

    @Test
    fun `a delayed read of defaults does not override a newer local save`() =
        withRuntimeManager { runtime, settingsService ->
            val defaults = runtime.currentSettings()
            val saved = settings(1).copy(rootLevel = LogLevel.WARN)
            val reads = AtomicInteger()
            val delayedRead = CountDownLatch(1)
            val release = CountDownLatch(1)
            `when`(settingsService.getSettings()).thenAnswer {
                if (reads.getAndIncrement() == 0) {
                    delayedRead.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    defaults
                } else saved
            }

            Executors.newSingleThreadExecutor().use { executor ->
                val pull = executor.submit { runtime.reconcile() }
                try {
                    check(delayedRead.await(5, TimeUnit.SECONDS))
                    runtime.reconcile()
                } finally {
                    release.countDown()
                }
                pull.get(5, TimeUnit.SECONDS)
                assertEquals(saved, runtime.currentSettings())
            }
        }

    @Test
    fun `a delayed read from an earlier Redis generation cannot replace the new generation`() =
        withRuntimeManager { runtime, settingsService ->
            val defaults = runtime.currentSettings()
            val old = settings(5)
            val recreated = settings(1).copy(
                settingsId = "256bf262-0873-43f5-9d87-bc58008e7b81",
                rootLevel = LogLevel.WARN,
            )
            val reads = AtomicInteger()
            val delayedRead = CountDownLatch(1)
            val release = CountDownLatch(1)
            `when`(settingsService.getSettings()).thenAnswer {
                when (reads.incrementAndGet()) {
                    1 -> old
                    2 -> {
                        delayedRead.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        old
                    }
                    3 -> recreated
                    else -> defaults
                }
            }

            runtime.reconcile()
            Executors.newSingleThreadExecutor().use { executor ->
                val pull = executor.submit { runtime.reconcile() }
                try {
                    check(delayedRead.await(5, TimeUnit.SECONDS))
                    runtime.reconcile()
                } finally {
                    release.countDown()
                }
                pull.get(5, TimeUnit.SECONDS)
                assertEquals(recreated, runtime.currentSettings())
            }

            runtime.reconcile()
            assertEquals(defaults, runtime.currentSettings())
            assertEquals(0L, runtime.snapshot().effectiveVersion)
        }

    private fun settings(version: Long, overrides: Map<String, LogLevel> = emptyMap()) = LoggingSettings(
        rootLevel = LogLevel.INFO,
        loggerLevels = overrides,
        outputTemplate = LoggingProperties.DEFAULT_OUTPUT_TEMPLATE,
        version = version,
        source = LoggingSettingsSource.REDIS,
        updatedAt = LocalDateTime.of(2026, 8, 8, 12, 0),
        updatedBy = 99,
        settingsId = "99bf67ee-bf44-431d-a88f-155c82dcbc2b",
    )

    private fun withRuntimeManager(action: (RuntimeLoggingManager, LoggingSettingsService) -> Unit) {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
        val audit = context.getLogger(LoggingSettingsService.AUDIT_LOGGER)
        val originalRootLevel = root.level
        val originalAuditLevel = audit.level
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val metrics = LoggingMetrics(SimpleMeterRegistry())
        val settingsService = mock(LoggingSettingsService::class.java)
        val runtime = RuntimeLoggingManager(properties, settingsService, LiveLogBuffer(properties, metrics), metrics)
        try {
            action(runtime, settingsService)
        } finally {
            runtime.close()
            audit.level = originalAuditLevel
            root.level = originalRootLevel
        }
    }
}
