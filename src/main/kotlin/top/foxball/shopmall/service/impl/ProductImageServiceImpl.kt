package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.multipart.MultipartFile
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.ProductImageDetails
import top.foxball.shopmall.service.ProductImageService
import top.foxball.shopmall.service.StableMediaKind
import top.foxball.shopmall.service.StableMediaLinks
import java.util.Locale
import java.util.UUID

@Service
@Transactional(readOnly = true)
class ProductImageServiceImpl(
    private val fileService: FileService,
    private val storedFileRepository: StoredFileRepository,
    private val adminAccessService: AdminAccessService,
    properties: FileProperties,
) : ProductImageService {
    private val links = StableMediaLinks(properties)

    @Transactional
    override fun upload(adminId: Long, files: List<MultipartFile>): List<ProductImageDetails> {
        return upload(adminId, files, StableMediaKind.IMAGE)
    }

    @Transactional
    override fun uploadVideos(adminId: Long, files: List<MultipartFile>): List<ProductImageDetails> {
        if (files.size != 1) throw ParamErrorException("商品展示视频每次只能上传 1 个文件")
        return upload(adminId, files, StableMediaKind.VIDEO)
    }

    private fun upload(
        adminId: Long,
        files: List<MultipartFile>,
        kind: StableMediaKind,
    ): List<ProductImageDetails> {
        adminAccessService.requireAdmin(adminId)
        files.forEach { file ->
            val contentType = file.contentType?.lowercase(Locale.ROOT)
            if (contentType !in kind.contentTypes) {
                throw ParamErrorException(
                    if (kind == StableMediaKind.IMAGE) "商品图片仅支持 JPEG、PNG、WebP 和 GIF"
                    else "商品展示视频仅支持 MP4、WebM 和 Ogg",
                )
            }
        }
        return fileService.upload(adminId, files).map { details ->
            ProductImageDetails(details.file, links.create(details.file.id, kind))
        }
    }

    override fun resolve(fileId: UUID, signatureValue: String): String {
        return resolve(fileId, signatureValue, StableMediaKind.IMAGE)
    }

    override fun resolveVideo(fileId: UUID, signatureValue: String): String {
        return resolve(fileId, signatureValue, StableMediaKind.VIDEO)
    }

    private fun resolve(fileId: UUID, signatureValue: String, kind: StableMediaKind): String {
        if (!links.isValid(fileId, kind, signatureValue)) throw ResourceNotFoundException()
        val file = storedFileRepository.findById(fileId).orElseThrow { ResourceNotFoundException() }
        if (!kind.accepts(file)) throw ResourceNotFoundException()
        return try {
            fileService.createDownloadLinks(file.ownerId, listOf(fileId), "public").single().signedDownloadUrl
        } catch (_: ForbiddenException) {
            throw ResourceNotFoundException()
        }
    }
}
