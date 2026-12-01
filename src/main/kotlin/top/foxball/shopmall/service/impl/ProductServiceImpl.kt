package top.foxball.shopmall.service.impl

import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.domain.Specification
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ProductAttribute
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductVariantAttribute
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.MaterialComponent
import top.foxball.shopmall.entity.jdbc.CareInstruction
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.entity.jdbc.Tag
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.TagRepository
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.service.AttributeValidationService
import top.foxball.shopmall.service.CreateProductCommand
import top.foxball.shopmall.service.OptionSignatureService
import top.foxball.shopmall.service.ProductService
import top.foxball.shopmall.service.ProductVariantInput
import top.foxball.shopmall.service.ProductVariantService
import top.foxball.shopmall.service.UpdateProductCommand
import top.foxball.shopmall.service.PublishedProductSummary
import top.foxball.shopmall.service.StableMediaKind
import top.foxball.shopmall.service.StableMediaLinks
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.UUID

@Service
@Transactional(readOnly = true)
class ProductServiceImpl(
    private val productRepository: ProductRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val categoryRepository: ProductCategoryRepository,
    private val variantRepository: ProductVariantRepository,
    private val tagRepository: TagRepository,
    private val attributeValidationService: AttributeValidationService,
    private val optionSignatureService: OptionSignatureService,
    private val productVariantService: ProductVariantService,
    private val storedFileRepository: StoredFileRepository,
    properties: FileProperties,
) : ProductService {
    private val stableMediaLinks = StableMediaLinks(properties)
    override fun listPublished(
        productTypeCode: String?,
        categoryId: Long?,
        keyword: String?,
        page: Int,
        size: Int,
        sortBy: ProductService.SortBy,
        ascending: Boolean,
    ): Page<PublishedProductSummary> {
        if (page < 0 || size !in 1..100) throw ParamErrorException("分页参数无效")
        val normalizedType = productTypeCode?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        val normalizedKeyword = keyword?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        val categoryIds = categoryId?.let { selected ->
            categoryRepository.findDescendantIds(selected).ifEmpty { listOf(selected) }
        }
        val specification = Specification<Product> { root, query, criteriaBuilder ->
            val predicates = mutableListOf(
                criteriaBuilder.equal(root.get<Product.Status>("status"), Product.Status.ACTIVE),
                criteriaBuilder.isNull(root.get<LocalDateTime>("deletedAt")),
            )
            if (normalizedType != null) {
                predicates += criteriaBuilder.equal(root.get<ProductType>("productType").get<String>("code"), normalizedType)
            }
            if (categoryIds != null) {
                predicates += root.get<ProductCategory>("category").get<Long>("id").`in`(categoryIds)
            }
            if (normalizedKeyword != null) {
                predicates += criteriaBuilder.like(criteriaBuilder.lower(root.get("name")), "%$normalizedKeyword%")
            }
            val activeVariant = query.subquery(Long::class.javaObjectType)
            val variantRoot = activeVariant.from(ProductVariant::class.java)
            activeVariant.select(variantRoot.get("id")).where(
                criteriaBuilder.equal(variantRoot.get<Product>("product"), root),
                criteriaBuilder.equal(variantRoot.get<ProductVariant.Status>("status"), ProductVariant.Status.ACTIVE),
            )
            predicates += criteriaBuilder.exists(activeVariant)
            if (query.resultType != java.lang.Long::class.java && query.resultType != Long::class.javaPrimitiveType) {
                val expression = when (sortBy) {
                    ProductService.SortBy.CREATED_AT -> root.get<LocalDateTime>("createdAt")
                    ProductService.SortBy.PRICE -> {
                        val aggregate = query.subquery(BigDecimal::class.java)
                        val variants = aggregate.from(ProductVariant::class.java)
                        aggregate.select(criteriaBuilder.min(variants.get("price"))).where(
                            criteriaBuilder.equal(variants.get<Product>("product"), root),
                            criteriaBuilder.equal(variants.get<ProductVariant.Status>("status"), ProductVariant.Status.ACTIVE),
                        )
                    }
                    ProductService.SortBy.SALES -> {
                        val aggregate = query.subquery(Long::class.javaObjectType)
                        val variants = aggregate.from(ProductVariant::class.java)
                        aggregate.select(criteriaBuilder.sum(variants.get<Long>("salesVolume"))).where(
                            criteriaBuilder.equal(variants.get<Product>("product"), root),
                            criteriaBuilder.equal(variants.get<ProductVariant.Status>("status"), ProductVariant.Status.ACTIVE),
                        )
                    }
                }
                query.orderBy(
                    if (ascending) criteriaBuilder.asc(expression) else criteriaBuilder.desc(expression),
                    if (ascending) criteriaBuilder.asc(root.get<Long>("id")) else criteriaBuilder.desc(root.get<Long>("id")),
                )
            }
            criteriaBuilder.and(*predicates.toTypedArray())
        }
        val products = productRepository.findAll(specification, PageRequest.of(page, size))
        val productIds = products.content.map { requireNotNull(it.id) }
        if (productIds.isEmpty()) return PageImpl(emptyList(), products.pageable, products.totalElements)
        val rows = productRepository.findListRowsByIds(productIds).associateBy { it.id }
        val images = productRepository.findImageSummariesByProductIds(productIds).groupBy { it.productId }
        val variants = variantRepository.findPublishedSummaries(productIds).groupBy { it.productId }
        return products.map { product ->
            val id = requireNotNull(product.id)
            val row = rows[id] ?: error("商品列表投影缺少商品 $id")
            PublishedProductSummary(
                id = row.id,
                version = row.version,
                productType = row.productType,
                categoryId = row.categoryId,
                name = row.name,
                status = row.status,
                images = images[id].orEmpty().map { image ->
                    ProductImage(image.imageUrl, image.altText, image.primary)
                },
                videoUrl = row.videoUrl,
                score = row.score,
                variants = variants[id].orEmpty(),
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }
    }

    override fun getPublished(id: Long): Product? =
        productRepository.findDetailedByIdAndStatus(id, Product.Status.ACTIVE)
            ?.takeIf { it.deletedAt == null }
            ?.also(::initialize)

    override fun getAdmin(id: Long): Product? = productRepository.findById(id).orElse(null)?.also { initialize(it) }

    @Transactional
    override fun create(command: CreateProductCommand): Product {
        validateProductFields(
            command.name,
            command.highlights,
            command.materials.map { it.name to it.percentage },
            command.images.map { it.url to it.primary },
            command.videoUrl,
            command.fitSense,
            command.description,
            command.designAndExtras,
            command.careInstructions,
            command.tagIds,
        )
        if (command.variants.size !in 1..200) throw ParamErrorException("商品必须包含 1 至 200 个 SKU")
        if (command.variants.any { it.id != null }) throw ParamErrorException("新商品 SKU 不能包含 id")
        val productType = productTypeRepository.findByIdForUpdate(command.productTypeId)
            ?: throw ParamErrorException("商品类型不存在")
        if (!productType.active) throw ParamErrorException("商品类型已停用")
        lockReferencedProductMedia(command.images.map { it.url }, command.videoUrl)
        val category = command.categoryId?.let {
            categoryRepository.findById(it).orElseThrow { ParamErrorException("商品分类不存在") }
        }
        val attributes = attributeValidationService.validateProduct(
            command.productTypeId,
            command.attributes.map { ProductAttribute(it.code, it.value) },
        )
        val tags = resolveTags(command.tagIds)
        val product = Product(
            productType = productType,
            category = category,
            name = command.name.trim(),
            status = command.status,
            highlights = command.highlights.map(String::trim).toMutableList(),
            materials = command.materials.map { MaterialComponent(it.name.trim(), it.percentage) }.toMutableList(),
            attributes = attributes.toMutableList(),
            images = command.images.map { ProductImage(it.url.trim(), it.altText?.trim()?.takeIf(String::isNotEmpty), it.primary) }.toMutableList(),
            videoUrl = command.videoUrl?.trim()?.takeIf(String::isNotEmpty),
            fitSense = command.fitSense?.trim()?.takeIf(String::isNotEmpty),
            description = command.description?.trim()?.takeIf(String::isNotEmpty),
            designAndExtras = command.designAndExtras.map(String::trim).toMutableList(),
            careInstructions = command.careInstructions.map { CareInstruction(it.trim()) }.toMutableList(),
            tags = tags.toMutableSet(),
        )
        val normalizedVariants = command.variants.map { input ->
            val sku = input.sku.trim().uppercase()
            if (!SKU.matches(sku)) throw ParamErrorException("SKU 格式无效")
            val size = input.size?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            if ((size?.length ?: 0) > 30) throw ParamErrorException("SKU 尺码不能超过 30 个字符")
            val color = input.color.trim()
            if (color.isEmpty() || color.length > 50) throw ParamErrorException("SKU 颜色无效")
            if (input.price <= BigDecimal.ZERO || input.price.scale() > 2 || input.price.precision() - input.price.scale() > 8) {
                throw ParamErrorException("SKU 价格必须是大于 0 的 USD 金额且最多两位小数")
            }
            if (input.warehouseVolume < 0 || input.displayOrder < 0) throw ParamErrorException("SKU 库存和排序值不能小于 0")
            val variantAttributes = attributeValidationService.validateVariant(
                command.productTypeId,
                input.attributes.map { ProductVariantAttribute(it.code, it.value) },
            )
            ProductVariant(
                sku = sku,
                size = size,
                color = color,
                price = input.price.setScale(2),
                warehouseVolume = input.warehouseVolume,
                displayOrder = input.displayOrder,
                status = input.status,
                attributes = variantAttributes.toMutableList(),
                optionSignature = optionSignatureService.generate(size, color, variantAttributes),
            )
        }
        if (normalizedVariants.map(ProductVariant::sku).distinct().size != normalizedVariants.size) {
            throw ParamErrorException("同一请求中的 SKU 不能重复")
        }
        if (normalizedVariants.map(ProductVariant::optionSignature).distinct().size != normalizedVariants.size) {
            throw ParamErrorException("同一商品中的 SKU 规格不能重复")
        }
        if (command.status == Product.Status.ACTIVE && normalizedVariants.none { it.status == ProductVariant.Status.ACTIVE }) {
            throw ParamErrorException("上架商品至少需要一个启用 SKU")
        }
        normalizedVariants.forEach { variant ->
            if (variantRepository.existsBySku(variant.sku)) throw ParamErrorException("SKU 已存在: ${variant.sku}")
            product.addVariant(variant)
        }
        return productRepository.saveAndFlush(product).also { initialize(it) }
    }

    @Transactional
    override fun update(id: Long, command: UpdateProductCommand): Product? {
        val typeId = productRepository.findProductTypeIdById(id) ?: return null
        productTypeRepository.findByIdForUpdate(typeId) ?: throw ParamErrorException("商品类型不存在")
        val product = productRepository.findByIdForUpdate(id) ?: return null
        if (command.version < 0) throw ParamErrorException("商品版本不能小于 0")
        if (product.version != command.version) throw ObjectOptimisticLockingFailureException(Product::class.java, id)
        if (product.deletedAt != null) throw ParamErrorException("已删除商品需先恢复")
        if (command.variants.size !in 1..200) throw ParamErrorException("商品必须包含 1 至 200 个 SKU")
        if (command.status == Product.Status.ACTIVE && command.variants.none { it.status == ProductVariant.Status.ACTIVE }) {
            throw ParamErrorException("上架商品至少需要一个启用 SKU")
        }
        validateProductFields(
            command.name,
            command.highlights,
            command.materials.map { it.name to it.percentage },
            command.images.map { it.url to it.primary },
            command.videoUrl,
            command.fitSense,
            command.description,
            command.designAndExtras,
            command.careInstructions,
            command.tagIds,
        )
        lockReferencedProductMedia(command.images.map { it.url }, command.videoUrl, product)
        val attributes = attributeValidationService.validateProduct(
            typeId,
            command.attributes.map { ProductAttribute(it.code, it.value) },
            product.attributes.toList(),
        )
        val tags = resolveTags(command.tagIds, product.tags)
        // 有顺序且存在唯一键的集合必须先整体删除并 flush，再按新顺序插入。
        product.materials.clear()
        product.attributes.clear()
        product.images.clear()
        productRepository.flush()
        product.category = command.categoryId?.let {
            categoryRepository.findById(it).orElseThrow { ParamErrorException("商品分类不存在") }
        }
        product.name = command.name.trim()
        product.status = command.status
        product.highlights.clear()
        product.highlights.addAll(command.highlights.map(String::trim))
        product.materials.addAll(command.materials.map { MaterialComponent(it.name.trim(), it.percentage) })
        product.attributes.addAll(attributes)
        product.images.addAll(command.images.map { ProductImage(it.url.trim(), it.altText?.trim()?.takeIf(String::isNotEmpty), it.primary) })
        product.videoUrl = command.videoUrl?.trim()?.takeIf(String::isNotEmpty)
        product.fitSense = command.fitSense?.trim()?.takeIf(String::isNotEmpty)
        product.description = command.description?.trim()?.takeIf(String::isNotEmpty)
        product.designAndExtras.clear()
        product.designAndExtras.addAll(command.designAndExtras.map(String::trim))
        product.careInstructions.clear()
        product.careInstructions.addAll(command.careInstructions.map { CareInstruction(it.trim()) })
        product.tags.clear()
        product.tags.addAll(tags)
        product.markUpdated()
        productRepository.saveAndFlush(product)
        productVariantService.replaceAll(id, command.variants)
            ?: throw IllegalStateException("商品在聚合更新过程中不存在")
        return productRepository.findById(id).orElseThrow().also { initialize(it) }
    }

    private fun lockReferencedProductMedia(
        imageUrls: Collection<String>,
        videoUrl: String?,
        existing: Product? = null,
    ) {
        val existingImageUrls = existing?.images.orEmpty().mapTo(mutableSetOf()) { it.url.trim() }
        val existingVideoUrl = existing?.videoUrl?.trim()
        val imageReferences = imageUrls.map { it.trim() to stableMediaLinks.mediaReference(it) }
        val videoReference = videoUrl?.trim()?.let { it to stableMediaLinks.mediaReference(it) }
        val fileIds = (imageReferences.mapNotNull { it.second?.fileId } + listOfNotNull(videoReference?.second?.fileId)).toSet()
        val files = if (fileIds.isEmpty()) emptyList() else storedFileRepository.findAllByIdForUpdate(fileIds)
        if (files.size != fileIds.size) throw ParamErrorException("商品图片或视频文件不存在或已被删除")
        val filesById = files.associateBy { requireNotNull(it.id) }
        val ticketFileIds = if (fileIds.isEmpty()) emptySet() else storedFileRepository.findReferencedTicketAttachmentIds(fileIds)
        imageReferences.forEach { (url, reference) ->
            if (reference != null && url !in existingImageUrls) {
                validateProductMedia(reference, StableMediaKind.IMAGE, filesById[reference.fileId], ticketFileIds)
            }
        }
        videoReference?.let { (url, reference) ->
            if (reference != null && url != existingVideoUrl) {
                validateProductMedia(reference, StableMediaKind.VIDEO, filesById[reference.fileId], ticketFileIds)
            }
        }
    }

    private fun validateProductMedia(
        reference: StableMediaLinks.MediaReference,
        kind: StableMediaKind,
        file: StoredFile?,
        ticketFileIds: Set<UUID>,
    ) {
        val mediaName = if (kind == StableMediaKind.IMAGE) "商品图片" else "商品展示视频"
        if (kind != reference.kind || (file != null && !kind.accepts(file))) {
            throw ParamErrorException(
                if (kind == StableMediaKind.IMAGE) "商品图片仅支持 JPEG、PNG、WebP 和 GIF"
                else "商品展示视频仅支持 MP4、WebM 和 Ogg",
            )
        }
        val signature = reference.signature
        if (file == null || signature == null || !stableMediaLinks.isValid(file.id, kind, signature)) {
            throw ParamErrorException("请使用上传后返回的完整${mediaName}地址")
        }
        if (file.id in ticketFileIds) {
            throw ParamErrorException("工单附件不能用作$mediaName")
        }
    }

    private fun validateProductFields(
        name: String,
        highlights: List<String>,
        materials: List<Pair<String, BigDecimal>>,
        images: List<Pair<String, Boolean>>,
        videoUrl: String?,
        fitSense: String?,
        description: String?,
        designAndExtras: List<String>,
        careInstructions: List<String>,
        tagIds: Set<Long>,
    ) {
        if (name.trim().isEmpty() || name.trim().length > 200) throw ParamErrorException("商品名称无效")
        validateTextList(highlights, 10, "商品卖点")
        validateTextList(designAndExtras, 12, "设计细节")
        validateTextList(careInstructions, 12, "洗护说明")
        if ((fitSense?.trim()?.length ?: 0) > 255) throw ParamErrorException("版型说明不能超过 255 个字符")
        if ((description?.trim()?.length ?: 0) > 4_000) throw ParamErrorException("商品描述不能超过 4000 个字符")
        if (materials.size > 10 || materials.any { it.first.trim().isEmpty() || it.first.trim().length > 100 }) {
            throw ParamErrorException("面料最多 10 项，名称必填且最多 100 个字符")
        }
        if (materials.any { (_, percentage) ->
                percentage <= BigDecimal.ZERO || percentage > BigDecimal("100.00") || percentage.scale() > 2
            }) {
            throw ParamErrorException("面料占比须大于 0 且不超过 100%，小数最多 2 位")
        }
        if (materials.isNotEmpty() && materials.fold(BigDecimal.ZERO) { total, item -> total + item.second }.compareTo(BigDecimal("100.00")) != 0) {
            throw ParamErrorException("面料占比合计必须为 100%")
        }
        if (materials.map { it.first.trim() }.distinct().size != materials.size) throw ParamErrorException("面料名称不能重复")
        if (images.map { it.first.trim() }.distinct().size != images.size) throw ParamErrorException("商品图片 URL 不能重复")
        if (images.size > 12 || images.any { it.first.isBlank() || it.first.length > 512 }) throw ParamErrorException("商品图片信息无效")
        if (images.isNotEmpty() && images.count { it.second } != 1) throw ParamErrorException("有商品图片时必须且只能指定一张主图")
        if ((videoUrl?.trim()?.length ?: 0) > 512) throw ParamErrorException("商品展示视频地址不能超过 512 个字符")
        if (videoUrl != null && videoUrl.trim().isNotEmpty() && !VIDEO_URL.matches(videoUrl.trim())) {
            throw ParamErrorException("商品展示视频地址必须是 http 或 https URL")
        }
        if (tagIds.size > 20 || tagIds.any { it <= 0 }) throw ParamErrorException("商品标签无效")
    }

    private fun validateTextList(values: List<String>, maxSize: Int, label: String) {
        if (values.size > maxSize || values.any { it.trim().isEmpty() || it.trim().length > 255 }) {
            throw ParamErrorException("$label 无效")
        }
    }

    private fun resolveTags(tagIds: Set<Long>, existing: Set<Tag> = emptySet()): List<Tag> {
        if (tagIds.isEmpty()) return emptyList()
        val tags = tagRepository.findAllByIdForUpdate(tagIds)
        if (tags.size != tagIds.size) throw ParamErrorException("包含不存在的标签")
        val inactiveTags = tags.filterNot { it.active }
        if (inactiveTags.isNotEmpty()) {
            val existingIds = existing.mapTo(mutableSetOf()) { it.id }
            if (inactiveTags.any { it.id !in existingIds }) throw ParamErrorException("包含已停用的标签，不能新增绑定")
        }
        return tags
    }

    private fun initialize(product: Product) {
        product.productType?.code
        product.category?.id
        product.highlights.size
        product.materials.size
        product.attributes.size
        product.images.size
        product.designAndExtras.size
        product.careInstructions.size
        product.tags.size
        product.variants.forEach { it.attributes.size }
    }

    private companion object {
        val SKU = Regex("^[A-Z0-9][A-Z0-9._-]{0,63}$")
        val VIDEO_URL = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    }
}
