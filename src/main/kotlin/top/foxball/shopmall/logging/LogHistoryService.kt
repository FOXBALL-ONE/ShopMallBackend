package top.foxball.shopmall.logging

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Service
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.service.AdminAccessService
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.name
import kotlin.math.min

/** Safely indexes and reads only files produced by [RotatingLogFileWriter]. */
@Service
class LogHistoryService(
    private val properties: LoggingProperties,
    private val adminAccessService: AdminAccessService,
    private val runtimeLoggingManager: RuntimeLoggingManager,
    private val metrics: LoggingMetrics,
) {
    /** Caps administrator-triggered filesystem work so it cannot flood the shared IO pool. */
    private val historyIoDispatcher = Dispatchers.IO.limitedParallelism(HISTORY_IO_PARALLELISM)

    /** Counts short-lived readers atomically so retention cannot race a lease release. */
    private val activeReads = ConcurrentHashMap<Path, Int>()
    private val readLeaseMonitor = Any()

    suspend fun listDates(adminId: Long, fromDate: LocalDate?, toDate: LocalDate?): List<LogDateSummary> =
        withContext(historyIoDispatcher) {
        adminAccessService.requireAdmin(adminId)
        val from = fromDate ?: LocalDate.now(properties.zoneId).minusDays(properties.retentionDays.toLong() - 1)
        val today = LocalDate.now(properties.zoneId)
        val retentionStart = today.minusDays(properties.retentionDays.toLong() - 1)
        val to = toDate ?: today
        require(!from.isAfter(to)) { "from_date must not be after to_date" }
        require(!to.isAfter(today)) { "to_date must not be in the future" }
        require(!from.isBefore(retentionStart)) {
            "from_date exceeds the configured retention period"
        }
        require(!from.isBefore(to.minusDays(properties.retentionDays.toLong() - 1))) {
            "Requested date range exceeds the configured retention period"
        }
        val summaries = generateSequence(from) { date -> date.plusDays(1).takeIf { !it.isAfter(to) } }
            .mapNotNull { date ->
                val files = scanDateFiles(date)
                files.takeIf { it.isNotEmpty() }?.let { valid ->
                    LogDateSummary(date, valid.size, valid.sumOf { it.sizeBytes })
                }
            }
            .toList()
            .sortedByDescending { it.date }
        metrics.historyRead("success")
        summaries
    }

    suspend fun listFiles(
        adminId: Long,
        date: LocalDate,
        cursor: Int,
        limit: Int,
        afterFile: String? = null,
    ): HistoryFilePage = withContext(historyIoDispatcher) {
        adminAccessService.requireAdmin(adminId)
        validateReadableDate(date)
        require(cursor >= 0) { "cursor must not be negative" }
        require(limit in 1..500) { "limit must be between 1 and 500" }
        val boundary = afterFile?.let {
            val match = requireNotNull(FILE_PATTERN.matchEntire(it)) { "Invalid after_file" }
            val time = runCatching {
                LocalDateTime.parse(match.groupValues[1], RotatingLogFileWriter.FILE_TIME_FORMAT)
            }.getOrNull()
            val rotation = match.groupValues[2].toIntOrNull()
            require(time != null && time.toLocalDate() == date && rotation != null) { "Invalid after_file" }
            time to rotation
        }
        val files = scanDateFiles(date).sortedWith(
            compareByDescending<HistoricalLogFile> { it.fileTime }.thenByDescending { it.rotationIndex },
        )
        val start = if (boundary == null) cursor else {
            files.indexOfFirst { file ->
                file.fileTime < boundary.first ||
                    (file.fileTime == boundary.first && file.rotationIndex < boundary.second)
            }.takeIf { it >= 0 } ?: files.size
        }
        val page = files.drop(start).take(limit)
        // Keep the numeric offset for callers using the legacy API.
        val nextCursor = (start + page.size).takeIf { page.isNotEmpty() && it < files.size }
        metrics.historyRead("success")
        HistoryFilePage(
            files = page,
            nextCursor = nextCursor,
            nextAfterFile = nextCursor?.let { page.last().filename },
        )
    }

    suspend fun readContent(
        adminId: Long,
        date: LocalDate,
        fileTime: LocalDateTime,
        rotationIndex: Int,
        afterOffset: Long?,
        tail: Boolean,
        query: String?,
        limit: Int,
    ): HistoryContentPage = withContext(historyIoDispatcher) {
        adminAccessService.requireAdmin(adminId)
        validateReadableDate(date)
        require(rotationIndex >= 0) { "rotation_index must not be negative" }
        require(limit in 1..500) { "limit must be between 1 and 500" }
        require(afterOffset == null || afterOffset >= 0) { "after_offset must not be negative" }
        require(query == null || query.length <= MAX_QUERY_LENGTH) { "query must not exceed $MAX_QUERY_LENGTH characters" }
        require(fileTime.toLocalDate() == date) { "file_time must be on the requested date" }
        require(fileTime.nano % NANOS_PER_MILLISECOND == 0) {
            "file_time must use millisecond precision"
        }
        if (tail) require(afterOffset == null) { "tail and after_offset cannot be used together" }

        val path = resolveFile(date, fileTime, rotationIndex)
        withReadLease(path) {
            val size = Files.size(path)
            val requestedOffset = when {
                afterOffset != null -> afterOffset.coerceAtMost(size)
                tail -> tailStartOffset(path, size, limit)
                else -> 0
            }
            val startOffset = normalizeLineStart(path, requestedOffset, size)
            val needle = query?.trim().orEmpty()
            val lines = ArrayList<HistoryLogLine>(limit)
            var position = startOffset
            var eof = true
            var reachedPartialTail = false
            val (active, finalSize) = RandomAccessFile(path.toFile(), "r").use { file ->
                val reader = BufferedLogLineReader(file, size, startOffset)
                while (reader.position < size) {
                    val lineStart = reader.position
                    // A page can carry one complete long line. Later lines must fit the remaining budget.
                    val maxLineBytes = if (lineStart == startOffset) {
                        MAX_HISTORY_LINE_BYTES
                    } else {
                        MAX_READ_BYTES - (lineStart - startOffset).toInt()
                    }
                    val bytes = reader.readLine(maxLineBytes)
                    if (bytes == null) {
                        reachedPartialTail = reader.position == size
                        eof = false
                        break
                    }
                    position = reader.position
                    val text = bytes.toString(StandardCharsets.UTF_8)
                    if (needle.isEmpty() || text.contains(needle, ignoreCase = true)) {
                        lines += HistoryLogLine(lineStart, position, text)
                    }
                    if (lines.size == limit || position - startOffset >= MAX_READ_BYTES) {
                        eof = reader.position >= size
                        break
                    }
                }
                val active = runtimeLoggingManager.snapshot().activeFile.relativePath == relativePath(path)
                // A rotation can finish writing the last record after the read's length snapshot.
                active to if (active) size else file.length()
            }
            val grewDuringRotation = finalSize > size
            val truncatedTail = reachedPartialTail && !active && !grewDuringRotation
            metrics.historyRead("success")
            HistoryContentPage(
                filename = path.name,
                fileSizeBytes = finalSize,
                active = active,
                lines = lines,
                nextOffset = if (truncatedTail) size else position,
                eof = (eof && !grewDuringRotation) || truncatedTail,
                truncatedTail = truncatedTail,
            )
        }
    }

    fun isBeingRead(path: Path): Boolean = synchronized(readLeaseMonitor) {
        activeReads[path.toAbsolutePath().normalize()]?.let { it > 0 } == true
    }

    /** Deletes a file only while holding the same monitor used to acquire/release read leases. */
    fun deleteIfNotBeingRead(path: Path): Boolean = synchronized(readLeaseMonitor) {
        val key = path.toAbsolutePath().normalize()
        if (activeReads[key]?.let { it > 0 } == true) return false
        Files.deleteIfExists(key)
    }

    private fun <T> withReadLease(path: Path, action: () -> T): T {
        val key = path.toAbsolutePath().normalize()
        synchronized(readLeaseMonitor) {
            if (!Files.exists(key, LinkOption.NOFOLLOW_LINKS)) {
                metrics.historyRead("not_found")
                throw ResourceNotFoundException("日志文件不存在")
            }
            activeReads.compute(key) { _, count -> (count ?: 0) + 1 }
        }
        try {
            return action()
        } finally {
            synchronized(readLeaseMonitor) {
                activeReads.compute(key) { _, count ->
                    when {
                        count == null || count <= 1 -> null
                        else -> count - 1
                    }
                }
            }
        }
    }

    private fun scanDateFiles(date: LocalDate): List<HistoricalLogFile> {
        val directory = dateDirectory(date)
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!isSafeDirectory(directory)) return emptyList()
        val activeRelativePath = runtimeLoggingManager.snapshot().activeFile.relativePath
        return Files.newDirectoryStream(directory).use { stream ->
            stream.mapNotNull { path -> parseFile(date, path, activeRelativePath) }.toList()
        }
    }

    private fun parseFile(date: LocalDate, path: Path, activeRelativePath: String?): HistoricalLogFile? {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(path) ||
            isOtherFileType(path) ||
            isReparsePoint(path)
        ) {
            return null
        }
        val match = FILE_PATTERN.matchEntire(path.fileName.toString()) ?: return null
        val fileTime = runCatching { LocalDateTime.parse(match.groupValues[1], RotatingLogFileWriter.FILE_TIME_FORMAT) }.getOrNull()
            ?: return null
        if (fileTime.toLocalDate() != date) return null
        val rotationIndex = match.groupValues[2].toIntOrNull() ?: return null
        val attributes = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return null
        if (!attributes.isRegularFile) return null
        return HistoricalLogFile(
            date = date,
            fileTime = fileTime,
            rotationIndex = rotationIndex,
            filename = path.fileName.toString(),
            sizeBytes = attributes.size(),
            modifiedAt = LocalDateTime.ofInstant(attributes.lastModifiedTime().toInstant(), properties.zoneId),
            active = activeRelativePath == relativePath(path),
        )
    }

    private fun resolveFile(date: LocalDate, fileTime: LocalDateTime, rotationIndex: Int): Path {
        val filename = "${fileTime.format(RotatingLogFileWriter.FILE_TIME_FORMAT)}-$rotationIndex.log"
        require(FILE_PATTERN.matches(filename)) { "Invalid log file identifier" }
        val directory = dateDirectory(date)
        val path = directory.resolve(filename).toAbsolutePath().normalize()
        require(path.startsWith(properties.rootPath)) { "Log file is outside the configured storage path" }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(path) ||
            isOtherFileType(path) ||
            isReparsePoint(path) ||
            !isSafeDirectory(directory)
        ) {
            metrics.historyRead("not_found")
            throw ResourceNotFoundException("日志文件不存在")
        }
        return path
    }

    private fun dateDirectory(date: LocalDate): Path = properties.rootPath
        .resolve(date.format(YEAR_FORMAT))
        .resolve(date.format(MONTH_FORMAT))
        .resolve(date.format(DAY_FORMAT))
        .toAbsolutePath()
        .normalize()

    private fun isSafeDirectory(directory: Path): Boolean {
        if (!directory.startsWith(properties.rootPath)) return false
        var current: Path? = directory
        while (current != null && current.startsWith(properties.rootPath)) {
            if (Files.isSymbolicLink(current) ||
                isOtherFileType(current) ||
                isReparsePoint(current) ||
                !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
            ) {
                return false
            }
            if (current == properties.rootPath) break
            current = current.parent
        }
        return true
    }

    private fun tailStartOffset(path: Path, size: Long, limit: Int): Long {
        val scanStart = (size - MAX_HISTORY_LINE_BYTES).coerceAtLeast(0)
        var newestLineEnd = 0L
        var firstLineStart = scanStart
        var completeLines = 0
        RandomAccessFile(path.toFile(), "r").use { reader ->
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var end = size
            while (end > scanStart) {
                val length = min(buffer.size.toLong(), end - scanStart).toInt()
                val start = end - length
                reader.seek(start)
                reader.readFully(buffer, 0, length)
                for (index in length - 1 downTo 0) {
                    if (buffer[index] != '\n'.code.toByte()) continue
                    val boundary = start + index + 1
                    if (newestLineEnd == 0L) {
                        // Ignore a trailing partial line when choosing the tail window.
                        newestLineEnd = boundary
                    } else {
                        if (completeLines > 0 && newestLineEnd - boundary > MAX_READ_BYTES) {
                            return firstLineStart
                        }
                        firstLineStart = boundary
                        if (++completeLines == limit) return firstLineStart
                    }
                }
                end = start
            }
        }
        return if (scanStart == 0L && (completeLines == 0 || newestLineEnd <= MAX_READ_BYTES)) {
            0
        } else {
            firstLineStart
        }
    }

    /** A client cursor is trusted only as a byte position, never as a line boundary. */
    private fun normalizeLineStart(path: Path, offset: Long, snapshotSize: Long): Long {
        if (offset <= 0 || offset >= snapshotSize) return offset
        RandomAccessFile(path.toFile(), "r").use { reader ->
            reader.seek(offset - 1)
            if (reader.read() == '\n'.code) return offset
            reader.seek(offset)
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var position = offset
            while (position < snapshotSize) {
                val read = reader.read(buffer, 0, min(buffer.size.toLong(), snapshotSize - position).toInt())
                if (read <= 0) break
                for (index in 0 until read) {
                    if (buffer[index] == '\n'.code.toByte()) return position + index + 1
                }
                position += read
            }
        }
        return snapshotSize
    }

    private class BufferedLogLineReader(
        private val reader: RandomAccessFile,
        private val snapshotSize: Long,
        startOffset: Long,
    ) {
        private val buffer = ByteArray(READ_BUFFER_BYTES)
        private var bufferIndex = 0
        private var bufferLimit = 0
        var position: Long = startOffset
            private set

        init {
            reader.seek(startOffset)
        }

        fun readLine(maxLineBytes: Int): ByteArray? {
            val output = ByteArrayOutputStream()
            while (position < snapshotSize) {
                if (bufferIndex >= bufferLimit) {
                    val read = reader.read(buffer, 0, min(buffer.size.toLong(), snapshotSize - position).toInt())
                    if (read <= 0) return null
                    bufferIndex = 0
                    bufferLimit = read
                }
                val available = min((bufferLimit - bufferIndex).toLong(), snapshotSize - position).toInt()
                var newlineIndex = -1
                for (index in bufferIndex until bufferIndex + available) {
                    if (buffer[index] == '\n'.code.toByte()) {
                        newlineIndex = index
                        break
                    }
                }
                if (newlineIndex >= 0) {
                    val length = newlineIndex - bufferIndex
                    if (output.size() + length >= maxLineBytes) return null
                    output.write(buffer, bufferIndex, length)
                    bufferIndex = newlineIndex + 1
                    position += length + 1L
                    return output.toByteArray()
                }
                if (output.size() + available >= maxLineBytes) return null
                output.write(buffer, bufferIndex, available)
                bufferIndex += available
                position += available
            }
            return null
        }
    }

    private fun relativePath(path: Path): String = properties.rootPath.relativize(path.toAbsolutePath().normalize())
        .toString()
        .replace('\\', '/')

    private fun isReparsePoint(path: Path): Boolean = runCatching {
        val attributes = Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS) as Int
        attributes and WINDOWS_REPARSE_POINT != 0
    }.getOrDefault(false)

    private fun isOtherFileType(path: Path): Boolean = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isOther
    }.getOrDefault(true)

    private fun validateReadableDate(date: LocalDate) {
        val today = LocalDate.now(properties.zoneId)
        require(!date.isAfter(today)) { "date must not be in the future" }
        require(!date.isBefore(today.minusDays(properties.retentionDays.toLong() - 1))) {
            "date exceeds the configured retention period"
        }
    }

    companion object {
        const val MAX_QUERY_LENGTH = 128
        const val MAX_READ_BYTES = 1_024 * 1_024
        const val READ_BUFFER_BYTES = 16 * 1_024
        const val WINDOWS_REPARSE_POINT = 0x400
        const val NANOS_PER_MILLISECOND = 1_000_000
        private const val HISTORY_IO_PARALLELISM = 4
        private val MAX_HISTORY_LINE_BYTES = LoggingProperties.MAX_FILE_SIZE_BYTES.toInt()
        val FILE_PATTERN = Regex("(\\d{8}T\\d{6}\\.\\d{3})-(0|[1-9]\\d*)\\.log")
        val YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy")
        val MONTH_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM")
        val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd")
    }
}
