package top.foxball.shopmall.logging

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.util.unit.DataSize
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.service.AdminAccessService
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogHistoryServiceTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private fun service(properties: LoggingProperties): LogHistoryService {
        val adminAccess = mock(AdminAccessService::class.java)
        val runtime = mock(RuntimeLoggingManager::class.java)
        `when`(runtime.snapshot()).thenReturn(
            RuntimeLoggingSnapshot(0, RuntimeLoggingStatus.UP, ActiveLogFile(null, 0, null, null, null, null), null),
        )
        return LogHistoryService(properties, adminAccess, runtime, LoggingMetrics(SimpleMeterRegistry()))
    }

    private fun createDirectory(date: LocalDate): Path {
        val directory = temporaryDirectory
            .resolve(date.format(LogHistoryService.YEAR_FORMAT))
            .resolve(date.format(LogHistoryService.MONTH_FORMAT))
            .resolve(date.format(LogHistoryService.DAY_FORMAT))
        Files.createDirectories(directory)
        return directory
    }

    private fun createSymbolicLinkOrSkip(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target.toAbsolutePath())
        } catch (exception: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links are not supported: ${exception.message}")
        } catch (exception: SecurityException) {
            assumeTrue(false, "Symbolic links are not permitted: ${exception.message}")
        } catch (exception: IOException) {
            assumeTrue(false, "Symbolic links are not available: ${exception.message}")
        }
    }

    @Test
    fun `history reads only complete lines and rejects outside identifiers`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val date = LocalDate.now(properties.zoneId)
        val fileTime = date.atTime(19, 25, 14, 238_000_000)
        val directory = createDirectory(date)
        val path = directory.resolve("${fileTime.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log")
        Files.writeString(path, "first line\nsecond line\npartial")

        val page = service.readContent(99, date, fileTime, 0, 3, false, null, 10)

        assertEquals(listOf("second line"), page.lines.map { it.text })
        assertTrue(page.eof)
        assertTrue(page.truncatedTail)
        assertEquals(Files.size(path), page.nextOffset)
        assertFailsWith<IllegalArgumentException> {
            service.readContent(99, date, fileTime.plusDays(1), 0, null, false, null, 10)
        }
    }

    @Test
    fun `retention boundary includes the configured number of calendar days`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString(), retentionDays = 3)
        val service = service(properties)
        val today = LocalDate.now(properties.zoneId)
        val oldestReadableDate = today.minusDays(properties.retentionDays.toLong() - 1)

        val page = service.listFiles(99, oldestReadableDate, 0, 10)

        assertTrue(page.files.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            service.listFiles(99, today.minusDays(properties.retentionDays.toLong()), 0, 10)
        }
        assertFailsWith<IllegalArgumentException> {
            service.listFiles(99, today.plusDays(1), 0, 10)
        }
    }

    @Test
    fun `history identifiers require millisecond precision and a nonnegative rotation`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val date = LocalDate.now(properties.zoneId)
        val fileTime = date.atTime(19, 25, 14, 238_000_000)

        assertFailsWith<IllegalArgumentException> {
            service.readContent(99, date, fileTime.plusNanos(1), 0, null, false, null, 10)
        }
        assertFailsWith<IllegalArgumentException> {
            service.readContent(99, date, fileTime, -1, null, false, null, 10)
        }
    }

    @Test
    fun `history rejects symbolic link directories and files`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val today = LocalDate.now(properties.zoneId)
        val directoryLinkDate = today
        val directoryFileTime = directoryLinkDate.atTime(10, 0, 0, 123_000_000)
        val directoryParent = temporaryDirectory
            .resolve(directoryLinkDate.format(LogHistoryService.YEAR_FORMAT))
            .resolve(directoryLinkDate.format(LogHistoryService.MONTH_FORMAT))
        Files.createDirectories(directoryParent)
        val directoryTarget = temporaryDirectory.resolve("directory-link-target")
        Files.createDirectories(directoryTarget)
        Files.writeString(
            directoryTarget.resolve("${directoryFileTime.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log"),
            "outside\n",
        )
        createSymbolicLinkOrSkip(
            directoryParent.resolve(directoryLinkDate.format(LogHistoryService.DAY_FORMAT)),
            directoryTarget,
        )

        assertTrue(service.listFiles(99, directoryLinkDate, 0, 10).files.isEmpty())
        assertFailsWith<ResourceNotFoundException> {
            service.readContent(99, directoryLinkDate, directoryFileTime, 0, null, false, null, 10)
        }

        val fileLinkDate = today.minusDays(1)
        val fileTime = fileLinkDate.atTime(11, 0, 0, 456_000_000)
        val fileDirectory = createDirectory(fileLinkDate)
        val fileTarget = temporaryDirectory.resolve("file-link-target.log")
        Files.writeString(fileTarget, "outside\n")
        createSymbolicLinkOrSkip(
            fileDirectory.resolve("${fileTime.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log"),
            fileTarget,
        )

        assertTrue(service.listFiles(99, fileLinkDate, 0, 10).files.isEmpty())
        assertFailsWith<ResourceNotFoundException> {
            service.readContent(99, fileLinkDate, fileTime, 0, null, false, null, 10)
        }
    }

    @Test
    fun `file cursor survives rotation and removal of the boundary file`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val metrics = LoggingMetrics(SimpleMeterRegistry())
        val service = service(properties)
        val time = LocalDate.now(properties.zoneId).minusDays(1).atTime(10, 0)
        val date = time.toLocalDate()
        val record = LogRecord(time, LogLevel.INFO, "test", "history.test", null, "ordinary line", "")
        RotatingLogFileWriter(properties, metrics, null).use { writer ->
            fun writeVersion(version: Int) {
                val formatter = RuntimeLogFormatter.compile("[v$version] ${properties.defaultOutputTemplate}")
                val rendered = formatter.render(record, properties.maxRecordSize.toBytes().toInt())
                writer.write(rendered, time, formatter.template, record.level)
            }
            writeVersion(1)
            writeVersion(2)
            val first = service.listFiles(99, date, 0, 1)
            assertEquals(1, first.files.single().rotationIndex)
            val cursor = assertNotNull(first.nextCursor)
            assertEquals(1, cursor)
            val afterFile = assertNotNull(first.nextAfterFile)
            assertEquals(0, service.listFiles(99, date, cursor, 1).files.single().rotationIndex)

            writeVersion(3)
            assertEquals(1, service.listFiles(99, date, cursor, 1).files.single().rotationIndex)
            val second = service.listFiles(99, date, cursor, 1, afterFile)
            assertEquals(0, second.files.single().rotationIndex)
            assertNull(second.nextCursor)
            Files.delete(createDirectory(date).resolve(first.files.single().filename))
            assertEquals(second, service.listFiles(99, date, cursor, 1, afterFile))
        }
    }

    @Test
    fun `a stable page recalculates its legacy continuation offset`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val date = LocalDate.now(properties.zoneId).minusDays(1)
        val directory = createDirectory(date)
        val prefix = date.atTime(10, 0).format(RotatingLogFileWriter.FILE_TIME_FORMAT)
        for (index in 0..11) Files.writeString(directory.resolve("$prefix-$index.log"), "line\n")
        val first = service.listFiles(99, date, 0, 2)
        Files.writeString(directory.resolve("$prefix-12.log"), "line\n")

        val next = service.listFiles(99, date, assertNotNull(first.nextCursor), 2, first.nextAfterFile)
        assertEquals(listOf(9, 8), next.files.map { it.rotationIndex })
        assertEquals(5, next.nextCursor)
        val oldContinuation = service.listFiles(99, date, assertNotNull(next.nextCursor), 2)
        assertEquals(listOf(7, 6), oldContinuation.files.map { it.rotationIndex })
    }

    @Test
    fun `stable continuations remain consecutive after the requested boundary disappears`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val date = LocalDate.now(properties.zoneId).minusDays(1)
        val directory = createDirectory(date)
        val prefix = date.atTime(10, 0).format(RotatingLogFileWriter.FILE_TIME_FORMAT)
        for (index in 0..5) Files.writeString(directory.resolve("$prefix-$index.log"), "line\n")
        val first = service.listFiles(99, date, 0, 2)
        assertEquals(listOf(5, 4), first.files.map { it.rotationIndex })
        val firstBoundary = assertNotNull(first.nextAfterFile)

        Files.delete(directory.resolve(firstBoundary))
        Files.writeString(directory.resolve("$prefix-6.log"), "line\n")
        Files.writeString(directory.resolve("$prefix-7.log"), "line\n")
        val second = service.listFiles(99, date, assertNotNull(first.nextCursor), 2, firstBoundary)
        assertEquals(listOf(3, 2), second.files.map { it.rotationIndex })
        val last = service.listFiles(99, date, assertNotNull(second.nextCursor), 2, assertNotNull(second.nextAfterFile))
        assertEquals(listOf(1, 0), last.files.map { it.rotationIndex })
        assertNull(last.nextCursor)
        assertNull(last.nextAfterFile)
    }

    @Test
    fun `history paginates a complete record larger than the usual page budget`() = runBlocking {
        val storageProperties = LoggingProperties(
            storagePath = temporaryDirectory.toString(),
            maxRecordSize = DataSize.ofMegabytes(2),
        )
        // Old files remain readable when the deployment later reduces the configured record size.
        val service = service(LoggingProperties(storagePath = temporaryDirectory.toString()))
        val time = LocalDate.now(storageProperties.zoneId).minusDays(1).atTime(12, 0)
        val date = time.toLocalDate()
        val formatter = RuntimeLogFormatter.compile(storageProperties.defaultOutputTemplate)
        val maximum = storageProperties.maxRecordSize.toBytes().toInt()
        val record = LogRecord(time, LogLevel.INFO, "test", "history.test", null, "before", "")
        val before = formatter.render(record, maximum)
        val long = formatter.render(record.copy(message = "中".repeat(LogHistoryService.MAX_READ_BYTES / 3 + 1)), maximum)
        val after = formatter.render(record.copy(message = "after"), maximum)
        RotatingLogFileWriter(storageProperties, LoggingMetrics(SimpleMeterRegistry()), null).use { writer ->
            for (rendered in listOf(before, long, after)) {
                writer.write(rendered, time, formatter.template, record.level)
            }
        }

        val first = service.readContent(99, date, time, 0, null, false, null, 10)
        assertEquals(listOf(before.text), first.lines.map { it.text })
        assertEquals(before.bytes.size.toLong(), first.nextOffset)
        assertFalse(first.eof)
        assertFalse(first.truncatedTail)

        val second = service.readContent(99, date, time, 0, first.nextOffset, false, null, 10)
        assertEquals(long.text, second.lines.single().text)
        assertEquals(first.nextOffset + long.bytes.size, second.nextOffset)
        assertFalse(second.eof)

        val third = service.readContent(99, date, time, 0, second.nextOffset, false, null, 10)
        assertEquals(listOf(after.text), third.lines.map { it.text })
        assertTrue(third.eof)
    }

    @Test
    fun `tail returns the latest complete long line before an unfinished write`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val date = LocalDate.now(properties.zoneId)
        val time = date.atTime(12, 0)
        val path = createDirectory(date).resolve("${time.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log")
        val longLine = "x".repeat(LogHistoryService.MAX_READ_BYTES + 1)
        Files.writeString(path, "before\n$longLine\npartial")

        val service = service(properties)
        val tail = service.readContent(99, date, time, 0, null, true, null, 10)

        assertEquals(longLine, tail.lines.single().text)
        assertEquals(Files.size(path) - "partial".length, tail.nextOffset)
        assertFalse(tail.eof)
        assertFalse(tail.truncatedTail)

        val finalPage = service.readContent(99, date, time, 0, tail.nextOffset, false, null, 10)
        assertTrue(finalPage.eof)
        assertTrue(finalPage.truncatedTail)
        assertTrue(finalPage.lines.isEmpty())
        assertEquals(Files.size(path), finalPage.nextOffset)
    }

    @Test
    fun `active partial record remains readable once completed`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val date = LocalDate.now(properties.zoneId)
        val time = date.atTime(12, 0)
        val path = createDirectory(date).resolve("${time.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log")
        Files.writeString(path, "first\nunfin")
        val relativePath = temporaryDirectory.relativize(path).toString().replace('\\', '/')
        val runtime = mock(RuntimeLoggingManager::class.java)
        `when`(runtime.snapshot()).thenReturn(
            RuntimeLoggingSnapshot(0, RuntimeLoggingStatus.UP, ActiveLogFile(relativePath, 6, time, 0, time, null), null),
        )
        val service = LogHistoryService(
            properties, mock(AdminAccessService::class.java), runtime, LoggingMetrics(SimpleMeterRegistry()),
        )

        val first = service.readContent(99, date, time, 0, null, false, null, 10)
        assertTrue(first.active)
        assertFalse(first.eof)
        assertFalse(first.truncatedTail)
        assertEquals(6L, first.nextOffset)

        Files.writeString(path, "ished\n", StandardOpenOption.APPEND)
        val finished = service.readContent(99, date, time, 0, first.nextOffset, false, null, 10)
        assertEquals(listOf("unfinished"), finished.lines.map { it.text })
        assertEquals(Files.size(path), finished.nextOffset)
        assertTrue(finished.eof)
        assertFalse(finished.truncatedTail)

        Files.writeString(path, "abandoned", StandardOpenOption.APPEND)
        `when`(runtime.snapshot()).thenReturn(
            RuntimeLoggingSnapshot(0, RuntimeLoggingStatus.UP, ActiveLogFile(null, 0, null, null, time, "write failed"), null),
        )
        val closed = service.readContent(99, date, time, 0, finished.nextOffset, false, null, 10)
        assertFalse(closed.active)
        assertTrue(closed.eof)
        assertTrue(closed.truncatedTail)
        assertTrue(closed.lines.isEmpty())
        assertEquals(Files.size(path), closed.nextOffset)
    }

    @Test
    fun `rotation after the length snapshot preserves the cursor until the sealed tail is read`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val date = LocalDate.now(properties.zoneId)
        val time = date.atTime(12, 0)
        val directory = createDirectory(date)

        for ((rotation, suffix) in listOf("ial\n", "ial").withIndex()) {
            val path = directory.resolve("${time.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-$rotation.log")
            Files.writeString(path, "first\npart")
            val runtime = mock(RuntimeLoggingManager::class.java)
            val sealed = RuntimeLoggingSnapshot(
                0, RuntimeLoggingStatus.UP, ActiveLogFile(null, 0, null, null, time, null), null,
            )
            // Finish the write during the first read, then expose the closed file.
            `when`(runtime.snapshot()).thenAnswer {
                Files.writeString(path, suffix, StandardOpenOption.APPEND)
                sealed
            }.thenReturn(sealed)
            val service = LogHistoryService(
                properties, mock(AdminAccessService::class.java), runtime, LoggingMetrics(SimpleMeterRegistry()),
            )

            val page = service.readContent(99, date, time, rotation, null, false, null, 10)
            assertEquals(listOf("first"), page.lines.map { it.text })
            assertEquals(6L, page.nextOffset)
            assertEquals(Files.size(path), page.fileSizeBytes)
            assertFalse(page.active)
            assertFalse(page.eof)
            assertFalse(page.truncatedTail)

            val tail = service.readContent(99, date, time, rotation, page.nextOffset, false, null, 10)
            val completed = suffix.endsWith('\n')
            assertEquals(if (completed) listOf("partial") else emptyList(), tail.lines.map { it.text })
            assertEquals(!completed, tail.truncatedTail)
            assertTrue(tail.eof)
            assertEquals(Files.size(path), tail.nextOffset)
        }
    }

    @Test
    fun `history reads a complete line that crosses the internal buffer boundary`() = runBlocking {
        val properties = LoggingProperties(storagePath = temporaryDirectory.toString())
        val service = service(properties)
        val date = LocalDate.now(properties.zoneId)
        val fileTime = date.atTime(20, 10, 0, 789_000_000)
        val directory = createDirectory(date)
        val path = directory.resolve("${fileTime.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-0.log")
        val longLine = "x".repeat(LogHistoryService.READ_BUFFER_BYTES + 73)
        Files.writeString(path, "$longLine\nsecond\n")

        val page = service.readContent(99, date, fileTime, 0, null, false, null, 2)

        assertEquals(listOf(longLine, "second"), page.lines.map { line -> line.text })
        assertTrue(page.eof)
    }
}
