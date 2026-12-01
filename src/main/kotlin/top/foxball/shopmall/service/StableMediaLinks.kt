package top.foxball.shopmall.service

import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.entity.jdbc.StoredFile
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal enum class StableMediaKind(val segment: String, val scope: String, val contentTypes: Set<String>) {
    IMAGE("product-images", "product-image", PRODUCT_IMAGE_CONTENT_TYPES),
    VIDEO("product-videos", "product-video", PRODUCT_VIDEO_CONTENT_TYPES);

    fun accepts(file: StoredFile): Boolean =
        file.storage == "local" && file.contentType?.lowercase(Locale.ROOT) in contentTypes
}

/** Stable media URLs use the same paths and signatures for publication and resolution. */
internal class StableMediaLinks(properties: FileProperties) {
    private val base = URI.create(properties.baseUrl.trimEnd('/'))
    private val key = SecretKeySpec(properties.signingSecret.toByteArray(UTF_8), "HmacSHA256")
    private val baseImageRoute = "${base.rawPath.orEmpty()}$IMAGE_ROUTE"
    private val baseVideoRoute = "${base.rawPath.orEmpty()}$VIDEO_ROUTE"

    fun create(fileId: UUID, kind: StableMediaKind): String =
        UriComponentsBuilder.fromUri(base)
            .pathSegment("api", kind.segment, fileId.toString())
            .queryParam("signature", signature(fileId, kind))
            .build(true)
            .toUriString()

    fun isValid(fileId: UUID, kind: StableMediaKind, value: String): Boolean =
        MessageDigest.isEqual(signature(fileId, kind).toByteArray(UTF_8), value.toByteArray(UTF_8))

    fun imageReference(value: String): MediaReference? =
        mediaReference(value)?.takeIf { it.kind == StableMediaKind.IMAGE }

    /** Returns null for ordinary URLs. An incomplete managed URL still has an identity for legacy retention. */
    fun mediaReference(value: String): MediaReference? {
        val trimmed = value.trim()
        val url = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            // Preserve the managed route identity when its query or fragment is malformed.
            val urlWithoutQuery = trimmed.substringBefore('#').substringBefore('?')
            runCatching { URI(urlWithoutQuery) }.getOrNull() ?: return null
        }
        val sameSite = !url.isAbsolute && url.rawAuthority == null
        if (!sameSite) {
            val scheme = url.scheme ?: base.scheme
            if (url.host == null || !url.host.equals(base.host, ignoreCase = true) ||
                !scheme.equals(base.scheme, ignoreCase = true) ||
                effectivePort(scheme, url.port) != effectivePort(base.scheme, base.port)
            ) return null
        }

        val rawPath = url.rawPath ?: return null
        val path = if (sameSite) "/${rawPath.trimStart('/')}" else rawPath
        val route = when {
            path.startsWith(baseImageRoute, ignoreCase = true) -> baseImageRoute to StableMediaKind.IMAGE
            sameSite && path.startsWith(IMAGE_ROUTE, ignoreCase = true) -> IMAGE_ROUTE to StableMediaKind.IMAGE
            path.startsWith(baseVideoRoute, ignoreCase = true) -> baseVideoRoute to StableMediaKind.VIDEO
            sameSite && path.startsWith(VIDEO_ROUTE, ignoreCase = true) -> VIDEO_ROUTE to StableMediaKind.VIDEO
            else -> return null
        }
        val routePath = route.first
        val id = path.substring(routePath.length).takeIf(UUID_FORMAT::matches)?.let(UUID::fromString)
        val signature = if (rawPath.startsWith(routePath) && url.rawUserInfo == null) {
            url.rawQuery?.split('&')?.mapNotNull { param ->
                val name = UriUtils.decode(param.substringBefore('='), UTF_8)
                if (name == "signature") UriUtils.decode(param.substringAfter('=', ""), UTF_8) else null
            }?.singleOrNull()
        } else null
        return MediaReference(route.second, id, signature)
    }

    private fun effectivePort(scheme: String?, port: Int): Int =
        if (port >= 0) port else if (scheme.equals("https", ignoreCase = true)) 443 else 80

    private fun signature(fileId: UUID, kind: StableMediaKind): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal("${kind.scope}:$fileId".toByteArray(UTF_8)))
    }

    data class MediaReference(val kind: StableMediaKind, val fileId: UUID?, val signature: String?)

    private companion object {
        val IMAGE_ROUTE = "/api/${StableMediaKind.IMAGE.segment}/"
        val VIDEO_ROUTE = "/api/${StableMediaKind.VIDEO.segment}/"
        val UUID_FORMAT = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)
    }
}
