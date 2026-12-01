package top.foxball.shopmall.service

import org.springframework.web.multipart.MultipartFile
import top.foxball.shopmall.entity.jdbc.StoredFile
import java.util.UUID

internal val PRODUCT_IMAGE_CONTENT_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")
internal val PRODUCT_VIDEO_CONTENT_TYPES = setOf("video/mp4", "video/webm", "video/ogg")

data class ProductImageDetails(
    val file: StoredFile,
    val stableUrl: String,
)

interface ProductImageService {
    fun upload(adminId: Long, files: List<MultipartFile>): List<ProductImageDetails>

    fun uploadVideos(adminId: Long, files: List<MultipartFile>): List<ProductImageDetails>

    fun resolve(fileId: UUID, signatureValue: String): String

    fun resolveVideo(fileId: UUID, signatureValue: String): String
}
