package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import top.foxball.shopmall.config.FileConfig
import top.foxball.shopmall.controller.ProductController
import top.foxball.shopmall.entity.jdbc.AttributeScope
import top.foxball.shopmall.entity.jdbc.AttributeValueType
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.entity.jdbc.Tag
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import top.foxball.shopmall.service.impl.FileServiceImpl
import top.foxball.shopmall.service.impl.ProductImageServiceImpl
import top.foxball.shopmall.service.impl.ProductServiceImpl
import top.foxball.shopmall.service.impl.ProductTypeServiceImpl
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import top.foxball.shopmall.service.impl.TagServiceImpl
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest(
    showSql = false,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:product-catalog-regression;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    ],
)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import(
    ProductServiceImpl::class, ProductVariantServiceImpl::class, ProductTypeServiceImpl::class, TagServiceImpl::class,
    AdminProductServiceImpl::class, AdminAccessService::class, AttributeValidationService::class, OptionSignatureService::class,
    FileConfig::class, HomeRecommendationCache::class,
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProductCatalogRegressionIntegrationTest @Autowired constructor(
    private val products: ProductService,
    private val variants: ProductVariantService,
    private val tagService: TagService,
    private val typeService: ProductTypeService,
    private val types: ProductTypeRepository,
    private val productRows: ProductRepository,
    private val variantRows: ProductVariantRepository,
    private val files: StoredFileRepository,
    private val inventory: AdminProductService,
    private val users: UserRepository,
    private val entityManager: EntityManager,
    private val fileProperties: FileProperties,
    private val adminAccess: AdminAccessService,
) {
    @Test
    fun `standalone SKU deletion requires zero stock and keeps prior adjustments after deletion`() {
        val command = newProduct()
        val sibling = command.variants.single()
        val target = skuInput(color = "Blue", stock = 8)
        val product = products.create(command.copy(variants = listOf(sibling, target)))
        val productId = requireNotNull(product.id)
        val targetId = requireNotNull(product.variants.single { it.sku == target.sku }.id)

        val error = assertFailsWith<ParamErrorException> { variants.delete(targetId) }
        assertTrue(error.message.orEmpty().contains("库存为 8"))
        assertEquals(8, variantRows.findById(targetId).orElseThrow().warehouseVolume)
        assertEquals(product.version, assertNotNull(products.getAdmin(productId)).version)
        assertTrue(inventory.listStockAdjustments(targetId, 0, 10).isEmpty)

        val username = "catalog-${UUID.randomUUID()}"
        val adminId = requireNotNull(users.saveAndFlush(
            User(email = "$username@example.test", username = username, role = Role.ADMIN),
        ).id)
        inventory.adjustStocks(listOf(targetId), -8, "Physical count", adminId, "zero-$targetId")
        assertTrue(variants.delete(targetId))
        assertFalse(variantRows.existsById(targetId))
        assertEquals(listOf(sibling.sku), variants.list(productId).map { it.sku })
        val audit = inventory.listStockAdjustments(targetId, 0, 10).content.single()
        assertEquals(8, audit.stockBefore)
        assertEquals(0, audit.stockAfter)
    }

    @Test
    fun `aggregate SKU removal with stock rolls back product fields price and version`() {
        val command = newProduct()
        val product = products.create(command.copy(variants = command.variants + skuInput(color = "Blue", stock = 8)))
        val productId = requireNotNull(product.id)
        val retained = product.variants.single { it.color == "Black" }
        val removed = product.variants.single { it.color == "Blue" }
        val replacement = product.edit().copy(
            name = "Renamed product",
            variants = listOf(retained.toInput().copy(price = BigDecimal("19.00"))),
        )

        val error = assertFailsWith<ParamErrorException> { products.update(productId, replacement) }
        assertTrue(error.message.orEmpty().contains(removed.sku))
        val reloaded = assertNotNull(products.getAdmin(productId))
        assertEquals(product.name, reloaded.name)
        assertEquals(product.version, reloaded.version)
        assertEquals(retained.price, reloaded.variants.single { it.id == retained.id }.price)
        assertEquals(8, reloaded.variants.single { it.id == removed.id }.warehouseVolume)
    }

    @Test
    fun `existing SKU can change price in either form after a new required attribute is defined`() {
        val command = newProduct(stock = 8)
        val original = products.create(command)
        val productId = requireNotNull(original.id)
        val existing = original.variants.single()
        val variantId = requireNotNull(existing.id)
        assertNotNull(typeService.createDefinition(
            command.productTypeId,
            AttributeDefinitionMutation(
                code = "finish", name = "Finish", scope = AttributeScope.VARIANT, valueType = AttributeValueType.ENUM,
                required = true, filterable = false, allowedValues = listOf("MATTE", "GLOSS"), maxLength = null,
                displayOrder = 0, active = true,
            ),
        ))

        val standalone = assertNotNull(variants.update(
            variantId, original.version, existing.toInput().copy(price = BigDecimal("12.00")),
        ))
        assertEquals(BigDecimal("12.00"), standalone.price)
        val afterStandalone = assertNotNull(products.getAdmin(productId))
        val aggregate = assertNotNull(products.update(productId, afterStandalone.edit().copy(
            variants = listOf(standalone.toInput().copy(price = BigDecimal("14.00"))),
        )))
        val edited = aggregate.variants.single()
        assertEquals(variantId, edited.id)
        assertEquals(BigDecimal("14.00"), edited.price)
        assertEquals(8, edited.warehouseVolume)
        assertEquals(existing.optionSignature, edited.optionSignature)
        assertTrue(edited.attributes.isEmpty())

        val newSku = skuInput(color = "Blue")
        assertEquals("缺少必填属性: finish", assertFailsWith<ParamErrorException> {
            variants.create(productId, newSku)
        }.message)
        assertEquals("缺少必填属性: finish", assertFailsWith<ParamErrorException> {
            variants.update(variantId, aggregate.version, edited.toInput().copy(size = "L"))
        }.message)
        val valid = assertNotNull(variants.create(productId, newSku.copy(
            attributes = listOf(ProductAttributeInput("finish", "MATTE")),
        )))
        assertEquals("MATTE", valid.attributes.single().value)
    }

    @Test
    fun `inactive tags disappear publicly and existing bindings can be retained or removed`() {
        val tag = tagService.create(Tag(name = "Seasonal ${UUID.randomUUID()}"))
        val tagId = requireNotNull(tag.id)
        val product = products.create(newProduct().copy(tagIds = setOf(tagId)))
        val productId = requireNotNull(product.id)
        val publicDetail = ProductController(products, ResponseBuilder())
        val mapper = jacksonObjectMapper()
        val initialResponse = mapper.valueToTree<JsonNode>(publicDetail.getPublishedProduct(productId).body?.data)
        assertEquals(tag.name, initialResponse.path("tags").path(0).asString())
        assertNotNull(tagService.update(tagId, Tag(name = tag.name, active = false)))

        val retained = assertNotNull(products.update(productId, product.edit().copy(name = "Updated product")))
        assertEquals(setOf(tagId), retained.tags.map { it.id }.toSet())
        val response = mapper.valueToTree<JsonNode>(publicDetail.getPublishedProduct(productId).body?.data)
        assertEquals(0, response.path("tags").size())
        val removed = assertNotNull(products.update(productId, retained.edit().copy(tagIds = emptySet())))
        assertTrue(removed.tags.isEmpty())

        val newCommand = newProduct().copy(tagIds = setOf(tagId))
        assertFailsWith<ParamErrorException> { products.create(newCommand) }
        assertNull(variantRows.findBySku(newCommand.variants.single().sku))
        assertFailsWith<ParamErrorException> { products.update(productId, removed.edit().copy(tagIds = setOf(tagId))) }
        assertTrue(assertNotNull(products.getAdmin(productId)).tags.isEmpty())
    }

    @Test
    fun `media binding checks both stable route and stored content type on create and update`() {
        val imageId = saveFile("cover.webp", "image/webp")
        val videoId = saveFile("demo.mp4", "video/mp4")
        val links = StableMediaLinks(fileProperties)
        val imageUrl = links.create(imageId, StableMediaKind.IMAGE)
        val videoUrl = links.create(videoId, StableMediaKind.VIDEO)
        val cover = ProductImageInput(imageUrl, null, true)
        val command = newProduct()
        val product = products.create(command.copy(images = listOf(cover), videoUrl = videoUrl))
        assertEquals(imageUrl, product.images.single().url)
        assertEquals(videoUrl, product.videoUrl)

        val rejectedCreate = newProduct()
        val wrongVideoRoute = assertFailsWith<ParamErrorException> {
            products.create(rejectedCreate.copy(videoUrl = imageUrl))
        }
        assertTrue(wrongVideoRoute.message.orEmpty().contains("商品展示视频"))
        assertNull(variantRows.findBySku(rejectedCreate.variants.single().sku))
        val wrongVideoMime = assertFailsWith<ParamErrorException> {
            products.create(rejectedCreate.copy(videoUrl = links.create(imageId, StableMediaKind.VIDEO)))
        }
        assertEquals("商品展示视频仅支持 MP4、WebM 和 Ogg", wrongVideoMime.message)

        val productId = requireNotNull(product.id)
        val wrongImageRoute = assertFailsWith<ParamErrorException> {
            products.update(productId, product.edit().copy(images = listOf(cover.copy(url = videoUrl))))
        }
        assertTrue(wrongImageRoute.message.orEmpty().contains("商品图片"))
        val wrongImageMime = assertFailsWith<ParamErrorException> {
            products.update(productId, product.edit().copy(
                images = listOf(cover.copy(url = links.create(videoId, StableMediaKind.IMAGE))),
            ))
        }
        assertEquals("商品图片仅支持 JPEG、PNG、WebP 和 GIF", wrongImageMime.message)
        val reloaded = assertNotNull(products.getAdmin(productId))
        assertEquals(product.version, reloaded.version)
        assertEquals(imageUrl, reloaded.images.single().url)
        assertEquals(videoUrl, reloaded.videoUrl)

        val externalVideo = "https://cdn.example.test/other/demo.mp4"
        val external = assertNotNull(products.update(productId, reloaded.edit().copy(videoUrl = externalVideo)))
        assertEquals(externalVideo, external.videoUrl)
    }

    @ParameterizedTest
    @EnumSource(AttributeScope::class)
    fun `active required definitions stay within the value capacity of their scope`(scope: AttributeScope) {
        val command = newProduct()
        val typeId = command.productTypeId
        val limit = if (scope == AttributeScope.VARIANT) 20 else 30
        fun definition(index: Int) = AttributeDefinitionMutation(
            code = "option_$index", name = "Option $index", scope = scope, valueType = AttributeValueType.ENUM,
            required = true, filterable = false, allowedValues = listOf("STANDARD"), maxLength = null,
            displayOrder = index, active = true,
        )

        val definitions = (1..limit).map { assertNotNull(typeService.createDefinition(typeId, definition(it))) }
        val overflow = definition(limit + 1)
        assertTrue(assertFailsWith<ParamErrorException> {
            typeService.createDefinition(typeId, overflow)
        }.message.orEmpty().contains("不能超过 $limit 个"))
        val inactive = assertNotNull(typeService.createDefinition(typeId, overflow.copy(active = false)))
        val optionalCommand = definition(limit + 2).copy(required = false)
        val optional = assertNotNull(typeService.createDefinition(typeId, optionalCommand))
        assertFailsWith<ParamErrorException> {
            typeService.updateDefinition(requireNotNull(inactive.id), overflow.copy(version = inactive.version))
        }
        assertFailsWith<ParamErrorException> {
            typeService.updateDefinition(
                requireNotNull(optional.id), optionalCommand.copy(required = true, version = optional.version),
            )
        }
        val first = definitions.first()
        assertNotNull(typeService.updateDefinition(
            requireNotNull(first.id), definition(1).copy(active = false, version = first.version),
        ))
        assertNotNull(typeService.updateDefinition(requireNotNull(inactive.id), overflow.copy(version = inactive.version)))

        val values = definitions.drop(1).map { ProductAttributeInput(it.code, "STANDARD") } +
            ProductAttributeInput(overflow.code, "STANDARD")
        val validProduct = if (scope == AttributeScope.PRODUCT) command.copy(attributes = values) else
            command.copy(variants = listOf(command.variants.single().copy(attributes = values)))
        assertNotNull(products.create(validProduct).id)
    }

    @Test
    fun `uploaded product media resolves after saving and a truncated address leaves the product unchanged`(@TempDir storage: Path) {
        val username = "media-admin-${UUID.randomUUID()}"
        val admin = users.saveAndFlush(User(username = username, email = "$username@example.test", role = Role.ADMIN))
        val localProperties = fileProperties.copy(storagePath = storage.toString())
        val fileService = FileServiceImpl(files, localProperties, FileLinkSigner(localProperties.signingSecret))
        val media = ProductImageServiceImpl(fileService, files, adminAccess, localProperties)
        val adminId = requireNotNull(admin.id)
        val cover = media.upload(adminId, listOf(MockMultipartFile("files", "cover.webp", "image/webp", byteArrayOf(1)))).single()
        val video = media.uploadVideos(adminId, listOf(MockMultipartFile("files", "demo.mp4", "video/mp4", byteArrayOf(2)))).single()
        val coverUrl = cover.stableUrl
        val videoUrl = video.stableUrl
        val image = ProductImageInput(coverUrl, null, true)
        val command = newProduct().copy(images = listOf(image), videoUrl = videoUrl)
        val saved = products.create(command)
        val productId = requireNotNull(saved.id)
        val stored = assertNotNull(products.getAdmin(productId))
        val coverSignature = URI.create(stored.images.single().url).query.substringAfter("signature=")
        val videoSignature = URI.create(assertNotNull(stored.videoUrl)).query.substringAfter("signature=")
        assertTrue(URI.create(media.resolve(cover.file.id, coverSignature)).path.endsWith("/api/files/${cover.file.id}/download"))
        assertTrue(URI.create(media.resolveVideo(video.file.id, videoSignature)).path.endsWith("/api/files/${video.file.id}/download"))

        assertEquals("请使用上传后返回的完整商品展示视频地址", assertFailsWith<ParamErrorException> {
            products.update(productId, stored.edit().copy(videoUrl = videoUrl.substringBefore('?')))
        }.message)
        assertEquals("请使用上传后返回的完整商品图片地址", assertFailsWith<ParamErrorException> {
            products.update(productId, stored.edit().copy(images = listOf(image.copy(url = coverUrl.substringBefore('?')))))
        }.message)
        val reloaded = assertNotNull(products.getAdmin(productId))
        assertEquals(stored.version, reloaded.version)
        assertEquals(coverUrl, reloaded.images.single().url)
        assertEquals(videoUrl, reloaded.videoUrl)
    }

    @Test
    @Transactional
    fun `unchanged legacy media bindings survive ordinary edits but new wrong bindings are rejected`() {
        val imageId = saveFile("legacy.webp", "image/webp")
        val videoId = saveFile("legacy.mp4", "video/mp4")
        val imageUrl = "${fileProperties.baseUrl.trimEnd('/')}/api/product-images/$imageId?signature=legacy-image"
        val videoUrl = "${fileProperties.baseUrl.trimEnd('/')}/api/product-videos/$videoId?signature=legacy-video"
        val product = products.create(newProduct().copy(
            images = listOf(ProductImageInput("https://legacy.example.test/image", null, true)),
            videoUrl = "https://legacy.example.test/video",
        ))
        val productId = requireNotNull(product.id)
        val stored = productRows.findById(productId).orElseThrow()
        stored.images.single().url = videoUrl
        stored.videoUrl = imageUrl
        productRows.saveAndFlush(stored)
        entityManager.clear()

        val edited = products.update(productId, products.getAdmin(productId)!!.edit().copy(name = "Legacy media retained"))
        assertEquals(videoUrl, assertNotNull(edited).images.single().url)
        assertEquals(imageUrl, edited.videoUrl)
        entityManager.clear()
        val persisted = productRows.findById(productId).orElseThrow()
        assertEquals(videoUrl, persisted.images.single().url)
        assertEquals(imageUrl, persisted.videoUrl)

        val replacement = edited.edit().copy(videoUrl = imageUrl.replace("legacy-image", "new-image"))
        assertFailsWith<ParamErrorException> { products.update(productId, replacement) }
    }

    private fun newProduct(stock: Int = 0): CreateProductCommand {
        val type = types.saveAndFlush(ProductType(
            code = "CATALOG_${UUID.randomUUID().toString().replace("-", "").uppercase()}", name = "Catalog type",
        ))
        return CreateProductCommand(
            productTypeId = requireNotNull(type.id),
            categoryId = null,
            name = "Catalog product",
            status = Product.Status.ACTIVE,
            highlights = emptyList(),
            materials = emptyList(),
            attributes = emptyList(),
            images = emptyList(),
            fitSense = null,
            description = null,
            designAndExtras = emptyList(),
            careInstructions = emptyList(),
            tagIds = emptySet(),
            variants = listOf(skuInput(color = "Black", stock = stock)),
        )
    }

    private fun Product.edit() = UpdateProductCommand(
        version = version,
        categoryId = null,
        name = name,
        status = status,
        highlights = emptyList(),
        materials = emptyList(),
        attributes = emptyList(),
        images = images.map { ProductImageInput(it.url, it.altText, it.primary) },
        videoUrl = videoUrl,
        fitSense = null,
        description = null,
        designAndExtras = emptyList(),
        careInstructions = emptyList(),
        tagIds = tags.map { requireNotNull(it.id) }.toSet(),
        variants = variants.map { it.toInput() },
    )

    private fun skuInput(color: String, stock: Int = 0) = ProductVariantInput(
        sku = "CATALOG-${UUID.randomUUID().toString().uppercase()}",
        size = "M",
        color = color,
        price = BigDecimal("10.00"),
        warehouseVolume = stock,
        status = ProductVariant.Status.ACTIVE,
        displayOrder = 0,
        attributes = emptyList(),
    )

    private fun ProductVariant.toInput() = ProductVariantInput(
        sku, size, color, price, warehouseVolume, status, displayOrder,
        attributes.map { ProductAttributeInput(it.code, it.value) }, requireNotNull(id),
    )

    private fun saveFile(name: String, contentType: String): UUID {
        val id = UUID.randomUUID()
        return files.saveAndFlush(StoredFile(
            id = id, ownerId = 21L, originalFilename = name, storedFilename = "$id-$name",
            relativePath = "catalog/$id-$name", contentType = contentType, sizeBytes = 5,
        )).id
    }
}
