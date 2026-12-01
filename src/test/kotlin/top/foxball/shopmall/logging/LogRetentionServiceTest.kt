package top.foxball.shopmall.logging

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import top.foxball.shopmall.service.AdminAccessService
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogRetentionServiceTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `retention deletes expired closed files and keeps the boundary date and active file`() {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString(), retentionDays = 3)
        val boundary = LocalDate.now(properties.zoneId).minusDays(2)
        val expired = writeFixture(boundary.minusDays(2), 0)
        val active = writeFixture(boundary.minusDays(1), 0)
        val retained = writeFixture(boundary, 0)
        val runtime = mock(RuntimeLoggingManager::class.java)
        `when`(runtime.snapshot()).thenReturn(snapshot(temporaryDirectory.relativize(active).joinToString("/")))
        val history = LogHistoryService(properties, mock(AdminAccessService::class.java), runtime, LoggingMetrics(SimpleMeterRegistry()))
        val scheduler = mock(ThreadPoolTaskScheduler::class.java)

        LogRetentionService(properties, runtime, history, scheduler).removeExpiredLogs()

        assertFalse(Files.exists(expired))
        assertTrue(Files.exists(active))
        assertTrue(Files.exists(retained))
    }

    @Test
    fun `retention continues deleting other expired files after one file cannot be removed`() {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString(), retentionDays = 1)
        val date = LocalDate.now(properties.zoneId).minusDays(2)
        val files = listOf(writeFixture(date, 0), writeFixture(date, 1), writeFixture(date.minusDays(1), 0))
        val runtime = mock(RuntimeLoggingManager::class.java)
        `when`(runtime.snapshot()).thenReturn(snapshot(null))
        val history = mock(LogHistoryService::class.java)
        val attempts = AtomicInteger()
        files.forEach { path ->
            `when`(history.deleteIfNotBeingRead(path)).thenAnswer {
                if (attempts.getAndIncrement() == 0) throw AccessDeniedException(path.fileName.toString())
                Files.deleteIfExists(path)
            }
        }

        LogRetentionService(properties, runtime, history, mock(ThreadPoolTaskScheduler::class.java)).removeExpiredLogs()

        assertEquals(files.size, attempts.get())
        assertEquals(1, files.count { Files.exists(it) })
    }

    private fun writeFixture(date: LocalDate, rotation: Int): Path {
        val directory = Files.createDirectories(temporaryDirectory
            .resolve(date.format(LogHistoryService.YEAR_FORMAT))
            .resolve(date.format(LogHistoryService.MONTH_FORMAT))
            .resolve(date.format(LogHistoryService.DAY_FORMAT)))
        val time = date.atTime(12, 0).format(RotatingLogFileWriter.FILE_TIME_FORMAT)
        return Files.writeString(directory.resolve("$time-$rotation.log"), "retention fixture\n")
    }

    private fun snapshot(active: String?) = RuntimeLoggingSnapshot(
        0, RuntimeLoggingStatus.UP, ActiveLogFile(active, 0, null, null, null, null), null,
    )
}
