package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.core.io.AbstractResource
import org.springframework.stereotype.Service
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.util.UriComponentsBuilder
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.service.DownloadableFile
import top.foxball.shopmall.service.FileDetails
import top.foxball.shopmall.service.FileLinkSigner
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.StableMediaKind
import top.foxball.shopmall.service.StableMediaLinks
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于本地文件系统的文件服务实现。
 *
 * 上传先写入受控存储目录再持久化元数据；删除在元数据事务提交后清理物理文件。
 */
@Service
class FileServiceImpl(
    private val fileRepository: StoredFileRepository,
    private val properties: FileProperties,
    private val linkSigner: FileLinkSigner,
) : FileService {
    private val storageRoot: Path = Paths.get(properties.storagePath).toAbsolutePath().normalize()
    private val deletionRoot = storageRoot.resolve(DELETION_STAGING_DIRECTORY)
    private val stableMediaLinks = StableMediaLinks(properties)
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        Files.createDirectories(storageRoot)
    }

    @Transactional
    override fun upload(ownerId: Long, files: List<MultipartFile>): List<FileDetails> =
        storeFiles(ownerId, files) { saved ->
            saved.map { storedFile -> fileDetails(storedFile, "user:${storedFile.ownerId}") }
        }

    @Transactional
    override fun uploadTicketAttachments(ownerId: Long, files: List<MultipartFile>): List<StoredFile> =
        storeFiles(ownerId, files) { it }

    private fun <T> storeFiles(
        ownerId: Long,
        files: List<MultipartFile>,
        result: (List<StoredFile>) -> T,
    ): T {
        validateUploadBatch(files)
        val stored = mutableListOf<StoredUpload>()
        try {
            files.forEach { stored += storeUpload(ownerId, it) }
            val saved = fileRepository.saveAllAndFlush(stored.map { it.metadata })
            val response = result(saved)
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCompletion(status: Int) {
                            if (status == TransactionSynchronization.STATUS_UNKNOWN) {
                                log.warn("Unknown upload transaction status for files {}", stored.map { it.metadata.id })
                            }
                            stored.forEach {
                                finishUpload(it, removeContent = status == TransactionSynchronization.STATUS_ROLLED_BACK)
                            }
                        }
                    },
                )
            } else {
                stored.forEach { finishUpload(it, removeContent = false) }
            }
            return response
        } catch (ex: Throwable) {
            stored.forEach { finishUpload(it, removeContent = true) }
            throw ex
        }
    }

    override fun list(ownerId: Long, pageable: Pageable): Page<FileDetails> =
        fileRepository.findAllDownloadableByOwnerId(ownerId, pageable).map { storedFile ->
            fileDetails(storedFile, "user:${storedFile.ownerId}")
        }

    override fun createDownloadLinks(
        ownerId: Long,
        fileIds: List<UUID>,
        scope: String?,
    ): List<FileDetails> {
        validateFileIds(fileIds)
        val filesById = findOwnedFiles(ownerId, fileIds).associateBy { it.id }
        val resolvedScope = resolveIssuableScope(ownerId, scope)
        if (fileRepository.findReferencedTicketAttachmentIds(fileIds).isNotEmpty()) {
            throw ForbiddenException("工单附件须通过所属工单下载")
        }
        return fileIds.map { fileId ->
            val storedFile = filesById.getValue(fileId)
            fileDetails(storedFile, resolvedScope)
        }
    }

    override fun openSignedDownload(
        fileId: UUID,
        scope: String,
        expiresAtEpochSeconds: Long,
        nonce: String,
        signature: String,
        authenticatedUserId: Long?,
        authenticatedAdmin: Boolean,
    ): DownloadableFile {
        if (!linkSigner.isValid(fileId, scope, expiresAtEpochSeconds, nonce, signature)) {
            throw fileNotFound()
        }
        val stored = fileRepository.findById(fileId).orElseThrow(::fileNotFound)
        if (!scopeAllows(stored, scope, authenticatedUserId, authenticatedAdmin)) throw fileNotFound()
        if (fileRepository.findReferencedTicketAttachmentIds(listOf(fileId)).isNotEmpty()) throw fileNotFound()
        return openAuthorizedFile(stored)
    }

    override fun openAuthorizedFile(file: StoredFile): DownloadableFile {
        if (file.storage != LOCAL_STORAGE) throw fileNotFound()
        val original = resolveStoredPath(file.relativePath)
        val resource = object : AbstractResource() {
            override fun getDescription(): String = "Stored file ${file.id}"

            override fun getFilename(): String = file.originalFilename

            override fun contentLength(): Long = file.sizeBytes

            override fun getInputStream(): InputStream = openStoredContent(file, original)
        }
        // Preserve the pre-response 404 without keeping a handle open for HEAD or 416 responses.
        try {
            resource.inputStream.use { }
        } catch (ex: IOException) {
            log.warn("Unable to open local file {} at {}", file.id, original, ex)
            throw fileNotFound()
        }
        return DownloadableFile(
            resource = resource,
            originalFilename = file.originalFilename,
            contentType = file.contentType,
            sizeBytes = file.sizeBytes,
        )
    }

    private fun openStoredContent(file: StoredFile, original: Path): InputStream {
        fun open(path: Path): FileChannel? {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
            val channel = try {
                FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
            try {
                if (channel.size() == file.sizeBytes) return channel
                log.warn("Local file length differs from metadata for file {} at {}", file.id, path)
            } catch (ex: Throwable) {
                try {
                    channel.close()
                } catch (closeFailure: IOException) {
                    ex.addSuppressed(closeFailure)
                }
                throw ex
            }
            channel.close()
            return null
        }

        open(original)?.let { return Channels.newInputStream(it) }
        // A committed row can outlive the process that staged its bytes. Try opening each
        // candidate directly. If reconciliation moves one first, recheck the original path.
        if (Files.isDirectory(deletionRoot, NOFOLLOW_LINKS)) {
            val candidates = try {
                Files.newDirectoryStream(deletionRoot, "${file.id}-*").use { candidates ->
                    candidates.filter { STAGED_FILENAME.matches(it.fileName.toString()) }
                }
            } catch (_: NoSuchFileException) {
                emptyList()
            }
            candidates.firstNotNullOfOrNull(::open)?.let { return Channels.newInputStream(it) }
        }
        return Channels.newInputStream(open(original) ?: throw NoSuchFileException(original.toString()))
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockManagedImageReferences(imageUrls: Collection<String>) {
        val ids = imageUrls.mapNotNull { value ->
            val reference = stableMediaLinks.imageReference(value) ?: return@mapNotNull null
            val id = reference.fileId
            val signature = reference.signature
            if (id == null || signature == null || !stableMediaLinks.isValid(id, StableMediaKind.IMAGE, signature)) {
                throw ParamErrorException("请选择通过商品图片上传后返回的完整图片地址")
            }
            id
        }.toSet()
        if (ids.isEmpty()) return

        val files = fileRepository.findAllByIdForUpdate(ids)
        if (files.size != ids.size) throw ParamErrorException("上传图片文件不存在或已被删除")
        if (files.any { !StableMediaKind.IMAGE.accepts(it) } ||
            fileRepository.findReferencedTicketAttachmentIds(ids).isNotEmpty()
        ) {
            throw ParamErrorException("请选择通过商品图片上传的 JPEG、PNG、WebP 或 GIF 文件")
        }
    }

    @Transactional
    override fun delete(ownerId: Long, fileId: UUID) {
        val stored = fileRepository.findAllByIdForUpdate(listOf(fileId)).singleOrNull() ?: throw fileNotFound()
        if (stored.ownerId != ownerId) {
            throw ForbiddenException("只能删除自己的文件")
        }
        ensureNotReferenced(listOf(stored))
        deleteStoredFiles(listOf(stored))
    }

    @Transactional
    override fun deleteBatch(ownerId: Long, fileIds: List<UUID>) {
        validateFileIds(fileIds)
        val files = fileRepository.findAllByIdForUpdate(fileIds)
        if (files.any { it.ownerId != ownerId }) throw ForbiddenException("只能访问自己的文件")
        if (files.size != fileIds.size) {
            throw ResourceNotFoundException("One or more files do not exist or are not available.")
        }
        ensureNotReferenced(files)
        deleteStoredFiles(files)
    }

    @Transactional
    override fun deleteAllByOwnerId(ownerId: Long) {
        deleteAllByOwnerIds(listOf(ownerId))
    }

    @Transactional
    override fun deleteAllByOwnerIds(ownerIds: Collection<Long>) {
        val distinctOwnerIds = ownerIds.distinct()
        if (distinctOwnerIds.isEmpty()) return

        val files = fileRepository.findAllByOwnerIdForUpdate(distinctOwnerIds)
        if (files.isEmpty()) return

        val referencedFileIds = findReferencedFileIds(files)
        val deletableFiles = files.filterNot { it.id in referencedFileIds }
        if (deletableFiles.isNotEmpty()) deleteStoredFiles(deletableFiles)
    }

    private fun ensureNotReferenced(files: Collection<StoredFile>) {
        if (findReferencedFileIds(files).isNotEmpty()) {
            throw ForbiddenException("文件仍被商品、历史订单、工单附件、用户头像或首页分类引用，不能删除")
        }
    }

    private fun findReferencedFileIds(files: Collection<StoredFile>): Set<UUID> {
        val ids = files.map(StoredFile::id)
        val candidateIds = ids.toSet()
        return fileRepository.findReferencedProductMediaIds(ids) +
            fileRepository.findReferencedTicketAttachmentIds(ids) +
            fileRepository.findCandidateAvatarOrHomeCategoryImageUrls(ids).mapNotNull { url ->
                // Keep genuine legacy references even when their stored address predates validation.
                stableMediaLinks.imageReference(url)?.fileId?.takeIf { it in candidateIds }
            }
    }

    private fun validateUploadBatch(files: List<MultipartFile>) {
        if (files.isEmpty()) throw ParamErrorException("At least one file is required.")
        if (files.size > properties.maxBatchSize) {
            throw ParamErrorException("A batch may contain at most ${properties.maxBatchSize} files.")
        }
        files.forEach { file ->
            if (file.size > properties.maxFileSizeBytes) {
                throw ParamErrorException("Each file must not exceed ${properties.maxFileSizeBytes} bytes.")
            }
            safeOriginalFilename(file)
        }
    }

    private fun validateFileIds(fileIds: List<UUID>) {
        if (fileIds.isEmpty()) throw ParamErrorException("At least one file id is required.")
        if (fileIds.size > properties.maxBatchSize) {
            throw ParamErrorException("A batch may contain at most ${properties.maxBatchSize} file ids.")
        }
        if (fileIds.distinct().size != fileIds.size) {
            throw ParamErrorException("File ids must not contain duplicates.")
        }
    }

    private fun findOwnedFiles(ownerId: Long, fileIds: List<UUID>): List<StoredFile> {
        val files = fileRepository.findAllByIdInAndOwnerId(fileIds, ownerId)
        if (files.size != fileIds.size) {
            if (fileRepository.findAllById(fileIds).any { it.ownerId != ownerId }) {
                throw ForbiddenException("只能访问自己的文件")
            }
            throw ResourceNotFoundException("One or more files do not exist or are not available.")
        }
        return files
    }

    private fun storeUpload(ownerId: Long, multipartFile: MultipartFile): StoredUpload {
        val originalFilename = safeOriginalFilename(multipartFile)
        val identifier = UUID.randomUUID()
        val datePath = LocalDate.now(ZoneOffset.UTC).toString().replace('-', '/')
        val storedFilename = "$identifier${extensionOf(originalFilename)}"
        val relativePath = "$datePath/$storedFilename"
        val target = resolveStoredPath(relativePath)
        val contentType = multipartFile.contentType?.take(255)
        val sizeBytes = multipartFile.size
        Files.createDirectories(target.parent)

        check(activeUploads.add(target)) { "Local upload path is already in use." }
        val channel = try {
            FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        } catch (ex: Throwable) {
            activeUploads.remove(target)
            throw ex
        }
        try {
            // The orphan sweep tries the same lock. Keep it through the outer transaction's completion.
            channel.lock(UPLOAD_LOCK_OFFSET, 1L, false)
            val sha256 = writeAndHash(multipartFile, channel)
            if (channel.size() != sizeBytes) throw IOException("Upload stream length differs from multipart metadata.")
            return StoredUpload(
                metadata = StoredFile(
                    id = identifier,
                    ownerId = ownerId,
                    originalFilename = originalFilename,
                    storedFilename = storedFilename,
                    relativePath = relativePath,
                    contentType = contentType,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                ),
                path = target,
                channel = channel,
            )
        } catch (ex: Throwable) {
            closeUploadChannel(channel, identifier, target)
            deleteLocalContent(identifier, target)
            throw ex
        }
    }

    private fun writeAndHash(file: MultipartFile, channel: FileChannel): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream.use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val bytes = ByteBuffer.wrap(buffer)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                bytes.clear().limit(read)
                while (bytes.hasRemaining()) {
                    channel.write(bytes)
                }
                digest.update(buffer, 0, read)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun resolveIssuableScope(ownerId: Long, requestedScope: String?): String {
        val scope = requestedScope?.trim()?.takeIf(String::isNotEmpty) ?: "user:$ownerId"
        if (scope == "public" || scope == "user:$ownerId") return scope
        throw ParamErrorException("Only public or the current user's file scope may be issued.")
    }

    private fun ttlFor(scope: String): Long = when {
        scope == "public" -> properties.signing.publicTtlSeconds
        scope.startsWith("user:") -> properties.signing.resolvedUserTtl(properties.downloadTokenTtlSeconds)
        // order / role:* 暂未提供签发入口（createDownloadLinks 仅签发 public/user），
        // 此处保留 TTL 分级供 secure-download 验签扩展点对齐设计文档 §5.4。
        scope == "role:admin" -> properties.signing.adminTtlSeconds
        scope.startsWith("order:") -> properties.signing.orderTtlSeconds
        else -> properties.signing.resolvedUserTtl(properties.downloadTokenTtlSeconds)
    }

    private fun fileDetails(storedFile: StoredFile, scope: String): FileDetails {
        val signedLink = linkSigner.sign(storedFile.id, scope, ttlFor(scope))
        val url = UriComponentsBuilder.fromUriString(properties.baseUrl.trimEnd('/'))
            .pathSegment("api", "files", storedFile.id.toString(), "download")
            .queryParam("scope", signedLink.scope)
            .queryParam("expires", signedLink.expiresAt.epochSecond)
            .queryParam("nonce", signedLink.nonce)
            .queryParam("signature", signedLink.signature)
            .build()
            .toUriString()
        return FileDetails(
            file = storedFile,
            signedDownloadUrl = url,
            downloadExpiresAt = LocalDateTime.ofInstant(signedLink.expiresAt, ZoneOffset.UTC),
            scope = signedLink.scope,
        )
    }

    /**
     * 校验 scope 是否允许下载当前文件。
     *
     * download 端点为 permitAll，user: scope 仅靠 HMAC 签名绑定（签名把 scope 字符串纳入摘要，
     * 篡改即失效），不叠加 JWT 二次校验——因此整个下载鉴权强依赖 [FileLinkSigner] 密钥保密。
     * 密钥一旦泄漏，任何文件的 user: 链接可被批量伪造；需配套密钥轮换机制。
     *
     * order:* 暂无签发入口，落到 else 视为不匹配；待补齐「文件归属订单 + 购买者」校验后开放。
     */
    private fun scopeAllows(
        stored: StoredFile,
        scope: String,
        authenticatedUserId: Long?,
        authenticatedAdmin: Boolean,
    ): Boolean = when {
        scope == "public" -> true
        scope == "user:${stored.ownerId}" -> true
        scope == "role:admin" -> authenticatedUserId != null && authenticatedAdmin
        else -> false
    }

    private fun fileNotFound() = ResourceNotFoundException("File does not exist or is no longer available.")

    private fun deleteStoredFiles(files: List<StoredFile>) {
        val staged = mutableListOf<StagedDeletion>()
        try {
            files.filter { it.storage == LOCAL_STORAGE }
                .forEach { stored -> stageForDeletion(stored)?.let(staged::add) }
        } catch (ex: Exception) {
            restoreStagedFiles(staged)
            throw IllegalStateException("Unable to stage file content for deletion.", ex)
        }
        val synchronizationActive = TransactionSynchronizationManager.isSynchronizationActive()
        if (synchronizationActive) registerDeletionSynchronization(staged)
        try {
            fileRepository.deleteAll(files)
            fileRepository.flush()
        } catch (ex: Exception) {
            restoreStagedFiles(staged)
            throw ex
        }
        if (!synchronizationActive) staged.forEach { deleteLocalContent(it.fileId, it.stagedPath) }
    }

    private fun registerDeletionSynchronization(staged: List<StagedDeletion>) {
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCompletion(status: Int) {
                    when (status) {
                        TransactionSynchronization.STATUS_COMMITTED ->
                            staged.forEach { deleteLocalContent(it.fileId, it.stagedPath) }
                        TransactionSynchronization.STATUS_ROLLED_BACK -> restoreStagedFiles(staged)
                        else -> log.warn("Unknown deletion transaction status for files {}", staged.map { it.fileId })
                    }
                }
            },
        )
    }

    private fun stageForDeletion(stored: StoredFile): StagedDeletion? {
        val originalPath = resolveStoredPath(stored.relativePath)
        if (!Files.exists(originalPath)) return null
        val stagedPath = deletionRoot.resolve("${stored.id}-${UUID.randomUUID()}")
        Files.createDirectories(stagedPath.parent)
        check(Files.isDirectory(deletionRoot, NOFOLLOW_LINKS)) { "File deletion staging must be a directory." }
        moveFile(originalPath, stagedPath)
        return StagedDeletion(stored.id, originalPath, stagedPath)
    }

    private fun restoreStagedFiles(staged: List<StagedDeletion>) {
        staged.asReversed().forEach { deletion ->
            try {
                restoreStagedFile(deletion.stagedPath, deletion.originalPath)
            } catch (ex: IOException) {
                log.warn("Unable to restore local file {} from {}", deletion.fileId, deletion.stagedPath, ex)
            }
        }
    }

    private fun restoreStagedFile(stagedPath: Path, originalPath: Path): Boolean {
        if (Files.notExists(stagedPath, NOFOLLOW_LINKS) || Files.exists(originalPath, NOFOLLOW_LINKS)) return false
        Files.createDirectories(originalPath.parent)
        return try {
            Files.move(stagedPath, originalPath)
            true
        } catch (_: FileAlreadyExistsException) {
            // Keep the staged copy for reconciliation if a concurrent restore created the target.
            false
        } catch (ex: NoSuchFileException) {
            if (!Files.isRegularFile(originalPath, NOFOLLOW_LINKS)) throw ex
            false
        }
    }

    internal fun reconcileStorage(transactions: TransactionOperations, orphanCutoff: FileTime) {
        var failed = 0
        var restored = 0
        var removed = 0
        try {
            if (Files.isDirectory(deletionRoot, NOFOLLOW_LINKS)) {
                Files.newDirectoryStream(deletionRoot).use { entries ->
                    for (path in entries) {
                        val match = STAGED_FILENAME.matchEntire(path.fileName.toString()) ?: continue
                        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue
                        val id = UUID.fromString(match.groupValues[1])
                        try {
                            // A live deletion holds this row lock until its database outcome is known.
                            transactions.executeWithoutResult {
                                val record = fileRepository.findAllByIdForUpdate(listOf(id)).singleOrNull()
                                if (record == null) {
                                    if (Files.deleteIfExists(path)) removed++
                                } else if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                                    val original = resolveStoredPath(record.relativePath)
                                    check(record.storage == LOCAL_STORAGE && Files.size(path) == record.sizeBytes) {
                                        "Staged content differs from file metadata."
                                    }
                                    if (Files.notExists(original, NOFOLLOW_LINKS)) {
                                        if (restoreStagedFile(path, original)) restored++
                                    } else {
                                        check(
                                            Files.isRegularFile(original, NOFOLLOW_LINKS) &&
                                                Files.mismatch(original, path) == -1L,
                                        ) {
                                            "Original and staged file content differ."
                                        }
                                        if (Files.deleteIfExists(path)) removed++
                                    }
                                }
                            }
                        } catch (ex: Exception) {
                            failed++
                            log.warn("Unable to reconcile staged local file {} at {}", id, path, ex)
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            failed++
            log.warn("Unable to scan local file deletion staging at {}", deletionRoot, ex)
        }
        try {
            Files.find(storageRoot, 4, { path, attributes ->
                attributes.isRegularFile && attributes.lastModifiedTime() < orphanCutoff &&
                    STORAGE_DATE_PATH.matches(storageRoot.relativize(path).joinToString("/") { it.toString() })
            }).use { entries ->
                val candidates = entries.iterator().asSequence().map { path ->
                    UUID.fromString(path.fileName.toString().substringBefore('.')) to path
                }
                for (batch in candidates.chunked(RECONCILIATION_BATCH_SIZE)) {
                    val existingIds = fileRepository.findAllById(batch.map { (id, _) -> id })
                        .mapTo(mutableSetOf(), StoredFile::id)
                    for ((id, path) in batch) {
                        if (id in existingIds || path in activeUploads) continue
                        try {
                            if (removeOrphan(id, path, orphanCutoff)) removed++
                        } catch (ex: Exception) {
                            failed++
                            log.warn("Unable to reconcile local upload {} at {}", id, path, ex)
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            failed++
            log.warn("Unable to scan local uploads at {}", storageRoot, ex)
        }
        if (failed + restored + removed > 0) {
            log.info("Local file reconciliation restored={} removed={} failed={}", restored, removed, failed)
        }
    }

    private fun removeOrphan(id: UUID, path: Path, cutoff: FileTime): Boolean {
        val orphan = try {
            FileChannel.open(path, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                val lock = channel.tryLock(UPLOAD_LOCK_OFFSET, 1L, false) ?: return false
                lock.use {
                    Files.getLastModifiedTime(path, NOFOLLOW_LINKS) < cutoff && !fileRepository.existsById(id)
                }
            }
        } catch (_: OverlappingFileLockException) {
            return false
        } catch (_: NoSuchFileException) {
            return false
        }
        return orphan && Files.deleteIfExists(path)
    }

    private fun moveFile(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target)
        }
    }

    private fun resolveStoredPath(relativePath: String): Path {
        val resolved = storageRoot.resolve(relativePath).normalize()
        if (!resolved.startsWith(storageRoot)) {
            throw ResourceNotFoundException("File does not exist or is no longer available.")
        }
        return resolved
    }

    private fun safeOriginalFilename(file: MultipartFile): String {
        val filename = file.originalFilename
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw ParamErrorException("Each upload must include a file name.")
        if (filename.length > MAX_ORIGINAL_FILENAME_LENGTH) {
            throw ParamErrorException("File name must not exceed $MAX_ORIGINAL_FILENAME_LENGTH characters.")
        }
        if (filename.any { it.code < MIN_PRINTABLE_CHARACTER || it.code == DELETE_CHARACTER }) {
            throw ParamErrorException("File name contains unsupported control characters.")
        }
        return filename
    }

    private fun extensionOf(filename: String): String {
        val extension = filename.substringAfterLast('.', missingDelimiterValue = "")
        return if (extension.matches(EXTENSION_PATTERN)) ".${extension.lowercase(Locale.ROOT)}" else ""
    }

    private fun deleteLocalContent(id: UUID, path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (ex: IOException) {
            log.warn("Unable to remove local file {} at {}", id, path, ex)
        }
    }

    private fun finishUpload(upload: StoredUpload, removeContent: Boolean) {
        closeUploadChannel(upload.channel, upload.metadata.id, upload.path)
        if (removeContent) deleteLocalContent(upload.metadata.id, upload.path)
    }

    private fun closeUploadChannel(channel: FileChannel, id: UUID, path: Path) {
        try {
            channel.close()
        } catch (ex: IOException) {
            log.warn("Unable to close local upload {} at {}", id, path, ex)
        } finally {
            activeUploads.remove(path)
        }
    }

    private data class StoredUpload(
        val metadata: StoredFile,
        val path: Path,
        val channel: FileChannel,
    )

    private data class StagedDeletion(
        val fileId: UUID,
        val originalPath: Path,
        val stagedPath: Path,
    )

    private companion object {
        const val MAX_ORIGINAL_FILENAME_LENGTH = 255
        const val MIN_PRINTABLE_CHARACTER = 32
        const val DELETE_CHARACTER = 127
        const val LOCAL_STORAGE = "local"
        const val DELETION_STAGING_DIRECTORY = ".deleting"
        const val UPLOAD_LOCK_OFFSET = Long.MAX_VALUE - 1
        const val RECONCILIATION_BATCH_SIZE = 256
        const val UUID_PATTERN = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
        val STAGED_FILENAME = Regex("($UUID_PATTERN)-$UUID_PATTERN")
        val STORAGE_DATE_PATH = Regex("[0-9]{4}/[0-9]{2}/[0-9]{2}/$UUID_PATTERN(?:\\.[a-z0-9]{1,10})?")
        val EXTENSION_PATTERN = Regex("[A-Za-z0-9]{1,10}")
        // Some platforms drop a process's file locks when another channel to the same file closes.
        val activeUploads: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    }
}
