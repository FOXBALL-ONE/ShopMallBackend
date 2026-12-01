package top.foxball.shopmall.controller

import org.springframework.core.io.Resource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpRange
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import top.foxball.shopmall.service.DownloadableFile
import java.nio.charset.StandardCharsets.UTF_8

internal fun DownloadableFile.toDownloadResponse(
    range: String?,
    inlineVideo: Boolean = false,
    privateAttachment: Boolean = false,
): ResponseEntity<Resource> {
    val response = HttpHeaders().apply {
        set(HttpHeaders.ACCEPT_RANGES, "bytes")
        set("X-Content-Type-Options", "nosniff")
        if (privateAttachment) set(HttpHeaders.CACHE_CONTROL, "private, no-store")
    }
    if (range != null) {
        try {
            val ranges = HttpRange.parseRanges(range)
            require(ranges.isNotEmpty())
            HttpRange.toResourceRegions(ranges, resource)
        } catch (_: IllegalArgumentException) {
            response.set(HttpHeaders.CONTENT_RANGE, "bytes */$sizeBytes")
            response.contentLength = 0
            return ResponseEntity(null, response, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
        }
    }

    val type = contentType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
        ?: MediaType.APPLICATION_OCTET_STREAM
    response.contentType = type
    response.contentDisposition = (if (inlineVideo && type.type == "video") {
        ContentDisposition.inline()
    } else {
        ContentDisposition.attachment()
    }).filename(originalFilename, UTF_8).build()
    // Spring MVC writes valid ranges. Multipart ranges include boundaries and per-part headers.
    if (range == null) response.contentLength = sizeBytes
    return ResponseEntity(resource, response, HttpStatus.OK)
}
