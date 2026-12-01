package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.anyList
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.core.io.FileSystemResource
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.util.UriComponentsBuilder
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.service.DownloadableFile
import top.foxball.shopmall.service.FileDetails
import top.foxball.shopmall.service.FileLinkSigner
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.impl.FileServiceImpl
import top.foxball.shopmall.shared.ResponseBuilder
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.Optional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileControllerTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var fileService: FileService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        fileService = mock(FileService::class.java)
        mockMvc = MockMvcBuilders.standaloneSetup(FileController(fileService, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
    }

    @Test
    fun `streams a range from the restored path after authorizing a staged download`() {
        val repository = mock(StoredFileRepository::class.java)
        val properties = FileProperties(storagePath = tempDir.toString())
        val service = FileServiceImpl(repository, properties, FileLinkSigner(properties.signingSecret))
        `when`(repository.saveAllAndFlush(anyList<StoredFile>())).thenAnswer { it.getArgument<List<StoredFile>>(0) }
        val uploaded = service.upload(
            42,
            listOf(MockMultipartFile("files", "report.txt", "text/plain", "payload".toByteArray())),
        ).single()
        val stored = uploaded.file
        `when`(repository.findById(stored.id)).thenReturn(Optional.of(stored))
        val original = tempDir.resolve(stored.relativePath)
        val staging = Files.createDirectories(tempDir.resolve(".deleting"))
        val staged = Files.move(original, staging.resolve("${stored.id}-${UUID.randomUUID()}"))
        val downloadUri = URI.create(uploaded.signedDownloadUrl)
        val query = UriComponentsBuilder.fromUri(downloadUri).build().queryParams
        val expires = requireNotNull(query.getFirst("expires")).toLong()
        val nonce = requireNotNull(query.getFirst("nonce"))
        val signature = requireNotNull(query.getFirst("signature"))
        val download = get(downloadUri.path).header(HttpHeaders.RANGE, "bytes=1-3")
        query.forEach { (name, values) -> download.queryParam(name, *values.toTypedArray()) }
        `when`(
            fileService.openSignedDownload(stored.id, uploaded.scope, expires, nonce, signature, null, false),
        ).thenAnswer {
            val resource = service.openSignedDownload(stored.id, uploaded.scope, expires, nonce, signature)
            Files.move(staged, original)
            resource
        }

        mockMvc.perform(download)
            .andExpect(status().isPartialContent)
            .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 1-3/7"))
            .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 3))
            .andExpect(content().string("ayl"))
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `lists current user files with pagination metadata`() {
        authenticate(42)
        val pageable = PageRequest.of(0, 10)
        `when`(fileService.list(42, pageable)).thenReturn(
            PageImpl(listOf(metadata()), pageable, 25),
        )

        mockMvc.perform(get("/api/files/mine").param("page", "1").param("size", "10"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.pagination.count").value(3))
            .andExpect(jsonPath("$.data.list[0].scope").value("user:42"))

        verify(fileService).list(42, pageable)
    }

    @Test
    fun `downloads with scope nonce signature and attachment headers`() {
        val fileId = UUID.randomUUID()
        val path = tempDir.resolve("report.txt")
        Files.writeString(path, "payload")
        `when`(
            fileService.openSignedDownload(
                fileId,
                "public",
                2_000_000_000,
                "nonce-1",
                "signature-1",
                null,
                false,
            ),
        ).thenReturn(DownloadableFile(FileSystemResource(path), "report.txt", MediaType.TEXT_PLAIN_VALUE, 7))

        mockMvc.perform(
            get("/api/files/$fileId/download")
                .queryParam("scope", "public")
                .queryParam("expires", "2000000000")
                .queryParam("nonce", "nonce-1")
                .queryParam("signature", "signature-1"),
        )
            .andExpect(status().isOk)
            .andExpect(content().string("payload"))
            .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 7))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("attachment")))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `signed downloads deliver complete multipart ranges and empty 416 responses`(protected: Boolean) {
        val fileId = UUID.randomUUID()
        val path = tempDir.resolve("video.mp4")
        Files.writeString(path, "0123456789")
        val authentication = TestingAuthenticationToken(42L, null, "ROLE_ADMIN")
        if (protected) SecurityContextHolder.getContext().authentication = authentication
        val scope = if (protected) "role:ADMIN" else "public"
        val endpoint = if (protected) "secure-download" else "download"
        `when`(fileService.openSignedDownload(
            fileId, scope, 2_000_000_000, "nonce", "signature", 42L.takeIf { protected }, protected,
        )).thenReturn(DownloadableFile(FileSystemResource(path), "video.mp4", "video/mp4", 10))

        fun request(range: String) = get("/api/files/$fileId/$endpoint")
            .queryParam("scope", scope)
            .queryParam("expires", "2000000000")
            .queryParam("nonce", "nonce")
            .queryParam("signature", "signature")
            .header(HttpHeaders.RANGE, range)
            .apply { if (protected) principal(authentication) }

        val multipart = mockMvc.perform(request("bytes=0-1,8-9"))
            .andExpect(status().isPartialContent)
            .andExpect(content().contentTypeCompatibleWith("multipart/byteranges"))
            .andReturn().response
        val body = multipart.contentAsString
        val boundary = requireNotNull(MediaType.parseMediaType(requireNotNull(multipart.contentType)).getParameter("boundary"))
        assertTrue(body.contains("Content-Range: bytes 0-1/10\r\n\r\n01"))
        assertTrue(body.contains("Content-Range: bytes 8-9/10\r\n\r\n89"))
        assertTrue(body.trimEnd().endsWith("--$boundary--"))
        multipart.getHeader(HttpHeaders.CONTENT_LENGTH)?.let {
            assertEquals(multipart.contentAsByteArray.size, it.toInt())
        }

        mockMvc.perform(request("bytes=20-30"))
            .andExpect(status().isRequestedRangeNotSatisfiable)
            .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes */10"))
            .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 0))
            .andExpect(content().bytes(byteArrayOf()))
    }

    @Test
    fun `ordinary download retires the legacy support ticket link scope`() {
        val fileId = UUID.randomUUID()

        mockMvc.perform(
            get("/api/files/$fileId/download")
                .queryParam("scope", "support-ticket")
                .queryParam("expires", "2000000000")
                .queryParam("nonce", "nonce-2")
                .queryParam("signature", "signature-2"),
        )
            .andExpect(status().isNotFound)

        verifyNoInteractions(fileService)
    }

    @Test
    fun `old userId download parameters are rejected`() {
        mockMvc.perform(
            get("/api/files/${UUID.randomUUID()}/download")
                .queryParam("userId", "42")
                .queryParam("expires", "2000000000")
                .queryParam("signature", "legacy"),
        ).andExpect(status().isBadRequest)
    }

    private fun authenticate(userId: Long) {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(userId, null)
    }

    private fun metadata() = FileDetails(
        file = StoredFile(
            id = UUID.randomUUID(),
            ownerId = 42,
            originalFilename = "report.txt",
            storedFilename = "stored-report.txt",
            relativePath = "2026/07/25/stored-report.txt",
            contentType = MediaType.TEXT_PLAIN_VALUE,
            sizeBytes = 7,
            sha256 = "hash",
            storage = "local",
            createdAt = LocalDateTime.parse("2026-07-25T08:00:00"),
        ),
        signedDownloadUrl = "https://files.test/download",
        downloadExpiresAt = LocalDateTime.parse("2026-07-25T08:05:00"),
        scope = "user:42",
    )
}
