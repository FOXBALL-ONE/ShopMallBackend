package top.foxball.shopmall.service

import org.mockito.Mockito.mock
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductImageSummary
import top.foxball.shopmall.repository.ProductListRow
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.TagRepository
import top.foxball.shopmall.service.impl.ProductServiceImpl
import java.math.BigDecimal
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProductServiceImplTest {
    private val productRepository = mock(ProductRepository::class.java)
    private val productTypeRepository = mock(ProductTypeRepository::class.java)
    private val categoryRepository = mock(ProductCategoryRepository::class.java)
    private val variantRepository = mock(ProductVariantRepository::class.java)
    private val tagRepository = mock(TagRepository::class.java)
    private val attributeValidationService = mock(AttributeValidationService::class.java)
    private val optionSignatureService = mock(OptionSignatureService::class.java)
    private val productVariantService = mock(ProductVariantService::class.java)
    private val storedFileRepository = mock(StoredFileRepository::class.java)
    private val service = ProductServiceImpl(
        productRepository,
        productTypeRepository,
        categoryRepository,
        variantRepository,
        tagRepository,
        attributeValidationService,
        optionSignatureService,
        productVariantService,
        storedFileRepository,
        FileProperties(),
    )

    @Test
    fun `published listing uses recursive category ids and batched scalar projections`() {
        val product = Product(id = 10, name = "Summer Dress", status = Product.Status.ACTIVE)
        val row = object : ProductListRow {
            override val id = 10L
            override val version = 3L
            override val productType = "DRESS"
            override val productTypeId = 1L
            override val categoryId = 4L
            override val name = "Summer Dress"
            override val status = Product.Status.ACTIVE
            override val deletedAt = null
            override val videoUrl = null
            override val score = 4.5f
            override val createdAt = null
            override val updatedAt = null
        }
        `when`(categoryRepository.findDescendantIds(3)).thenReturn(listOf(3, 4))
        val specificationExecutor = productRepository as JpaSpecificationExecutor<Product>
        `when`(specificationExecutor.findAll(any(), org.mockito.ArgumentMatchers.eq(PageRequest.of(0, 24))))
            .thenReturn(PageImpl(listOf(product)))
        `when`(productRepository.findListRowsByIds(listOf(10))).thenReturn(listOf(row))
        `when`(productRepository.findImageSummariesByProductIds(listOf(10))).thenReturn(emptyList<ProductImageSummary>())
        `when`(variantRepository.findPublishedSummaries(listOf(10))).thenReturn(emptyList())

        val result = service.listPublished(categoryId = 3)

        assertEquals(4L, result.content.single().categoryId)
        assertEquals("DRESS", result.content.single().productType)
        assertEquals(0, result.content.single().variants.size)
        verify(categoryRepository).findDescendantIds(3)
        verify(categoryRepository, never()).findAll()
        verify(productRepository).findListRowsByIds(listOf(10))
        verify(productRepository).findImageSummariesByProductIds(listOf(10))
    }

    @Test
    fun `creating a product rejects material percentages that exceed database precision`() {
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(ProductType(id = 1, code = "DRESS", name = "Dress"))
        val command = createCommand(Product.Status.INACTIVE, ProductVariant.Status.ACTIVE).copy(
            materials = listOf(
                ProductMaterialInput("Nylon", BigDecimal("33.333")),
                ProductMaterialInput("Cotton", BigDecimal("66.667")),
            ),
        )

        val error = assertFailsWith<ParamErrorException> { service.create(command) }

        assertEquals("面料占比须大于 0 且不超过 100%，小数最多 2 位", error.message)
        verify(productRepository, never()).saveAndFlush(any(Product::class.java))
    }

    @Test
    fun `creating a published product requires an active variant`() {
        val type = ProductType(id = 1, code = "DRESS", name = "Dress")
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(type)
        `when`(attributeValidationService.validateProduct(1, emptyList())).thenReturn(emptyList())
        `when`(attributeValidationService.validateVariant(1, emptyList())).thenReturn(emptyList())
        `when`(tagRepository.findAllById(emptySet())).thenReturn(emptyList())
        `when`(optionSignatureService.generate("M", "Blue", emptyList())).thenReturn("signature")

        assertFailsWith<ParamErrorException> {
            service.create(createCommand(Product.Status.ACTIVE, ProductVariant.Status.INACTIVE))
        }

        verify(productRepository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any(Product::class.java))
    }

    @Test
    fun `updating a product to published locks it and requires an active variant`() {
        val product = Product(
            id = 10,
            productType = ProductType(id = 1, code = "DRESS", name = "Dress"),
            name = "Draft Dress",
            status = Product.Status.INACTIVE,
        )
        `when`(productRepository.findByIdForUpdate(10)).thenReturn(product)
        `when`(productRepository.findProductTypeIdById(10)).thenReturn(1)
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(product.productType)
        `when`(
            variantRepository.countByProduct_IdAndStatus(10, ProductVariant.Status.ACTIVE),
        ).thenReturn(0)

        assertFailsWith<ParamErrorException> {
            service.update(
                10,
                UpdateProductCommand(
                    version = product.version,
                    categoryId = null,
                    name = "Published Dress",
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
                    variants = createCommand(
                        Product.Status.ACTIVE,
                        ProductVariant.Status.INACTIVE,
                    ).variants,
                ),
            )
        }

        verify(productRepository).findByIdForUpdate(10)
    }

    @Test
    fun `product media write rejects a file that was deleted before the media lock`() {
        val fileId = java.util.UUID.randomUUID()
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(ProductType(id = 1, code = "DRESS", name = "Dress"))
        val command = createCommand(Product.Status.INACTIVE, ProductVariant.Status.INACTIVE).copy(
            images = listOf(
                ProductImageInput(
                    url = StableMediaLinks(FileProperties()).create(fileId, StableMediaKind.IMAGE),
                    altText = null,
                    primary = true,
                ),
            ),
        )

        assertFailsWith<ParamErrorException> { service.create(command) }

        verify(storedFileRepository).findAllByIdForUpdate(setOf(fileId))
        verify(productRepository, never()).saveAndFlush(any(Product::class.java))
    }

    private fun createCommand(
        productStatus: Product.Status,
        variantStatus: ProductVariant.Status,
    ) = CreateProductCommand(
        productTypeId = 1,
        categoryId = null,
        name = "Summer Dress",
        status = productStatus,
        highlights = emptyList(),
        materials = emptyList(),
        attributes = emptyList(),
        images = emptyList(),
        fitSense = null,
        description = null,
        designAndExtras = emptyList(),
        careInstructions = emptyList(),
        tagIds = emptySet(),
        variants = listOf(
            ProductVariantInput(
                sku = "DRESS-BLUE-M",
                size = "M",
                color = "Blue",
                price = BigDecimal("49.90"),
                warehouseVolume = 5,
                status = variantStatus,
                displayOrder = 0,
                attributes = emptyList(),
            ),
        ),
    )
}
