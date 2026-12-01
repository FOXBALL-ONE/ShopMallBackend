package top.foxball.shopmall.service

import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ProductVariantServiceImplTest {
    private val productRepository = mock(ProductRepository::class.java)
    private val variantRepository = mock(ProductVariantRepository::class.java)
    private val shoppingCartRepository = mock(ShoppingCartRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
    private val attributeValidationService = mock(AttributeValidationService::class.java)
    private val optionSignatureService = mock(OptionSignatureService::class.java)
    private val productTypeRepository = mock(ProductTypeRepository::class.java)
    private val service = ProductVariantServiceImpl(
        productRepository,
        variantRepository,
        shoppingCartRepository,
        orderItemRepository,
        attributeValidationService,
        optionSignatureService,
        productTypeRepository,
    )

    @Test
    fun `creating a variant locks its product and normalizes the sku and price`() {
        val product = product()
        val input = input(sku = " bikini-blue-l ", status = ProductVariant.Status.ACTIVE)
        `when`(productRepository.findByIdForUpdate(10)).thenReturn(product)
        `when`(productRepository.findProductTypeIdById(10)).thenReturn(1)
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(product.productType)
        `when`(attributeValidationService.validateVariant(1, emptyList())).thenReturn(emptyList())
        `when`(optionSignatureService.generate("L", "Blue", emptyList())).thenReturn("signature-l-blue")
        `when`(variantRepository.saveAndFlush(any(ProductVariant::class.java))).thenAnswer {
            it.getArgument<ProductVariant>(0).apply { id = 22 }
        }

        val created = service.create(10, input)!!

        assertEquals("BIKINI-BLUE-L", created.sku)
        assertEquals(BigDecimal("29.90"), created.price)
        assertSame(product, created.product)
        assertEquals(22, created.id)
        verify(productRepository).findByIdForUpdate(10)
        verify(variantRepository).saveAndFlush(created)
    }

    @Test
    fun `normal update cannot deactivate the last active variant of a published product`() {
        val product = product(status = Product.Status.ACTIVE)
        val variant = variant(product, status = ProductVariant.Status.ACTIVE)
        `when`(variantRepository.findProductIdById(20)).thenReturn(10)
        `when`(productRepository.findByIdForUpdate(10)).thenReturn(product)
        `when`(productRepository.findProductTypeIdById(10)).thenReturn(1)
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(product.productType)
        `when`(variantRepository.findDetailedById(20)).thenReturn(variant)
        `when`(attributeValidationService.validateVariant(1, emptyList(), preserveExistingSpec = true)).thenReturn(emptyList())
        `when`(optionSignatureService.generate("M", "Blue", emptyList())).thenReturn("signature-m-blue")
        `when`(
            variantRepository.countByProduct_IdAndStatus(10, ProductVariant.Status.ACTIVE),
        ).thenReturn(1)

        assertFailsWith<ParamErrorException> {
            service.update(20, product.version, input(sku = variant.sku, status = ProductVariant.Status.INACTIVE))
        }

        verify(productRepository).findByIdForUpdate(10)
        verify(variantRepository, never()).saveAndFlush(any(ProductVariant::class.java))
    }

    @Test
    fun `deleting the last active variant is rejected even when an inactive variant remains`() {
        val product = product(status = Product.Status.ACTIVE)
        val active = variant(product, id = 20, status = ProductVariant.Status.ACTIVE)
        val inactive = variant(product, id = 21, status = ProductVariant.Status.INACTIVE)
        `when`(variantRepository.findProductIdById(20)).thenReturn(10)
        `when`(productRepository.findByIdForUpdate(10)).thenReturn(product)
        `when`(productRepository.findProductTypeIdById(10)).thenReturn(1)
        `when`(productTypeRepository.findByIdForUpdate(1)).thenReturn(product.productType)
        `when`(variantRepository.findAllByIdForUpdate(listOf(20))).thenReturn(listOf(active))
        `when`(variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(10))
            .thenReturn(listOf(active, inactive))
        `when`(
            variantRepository.countByProduct_IdAndStatus(10, ProductVariant.Status.ACTIVE),
        ).thenReturn(1)

        assertFailsWith<ParamErrorException> { service.delete(20) }

        verify(variantRepository, never()).delete(active)
    }

    @Test
    fun `batch status changes lock products before variants in id order`() {
        val firstProduct = product()
        val secondProduct = product().apply { id = 12 }
        val firstVariant = variant(secondProduct, id = 20, status = ProductVariant.Status.ACTIVE)
        val secondVariant = variant(firstProduct, id = 21, status = ProductVariant.Status.ACTIVE)
        val variants = listOf(firstVariant, secondVariant)
        `when`(variantRepository.findProductIdById(20)).thenReturn(12)
        `when`(variantRepository.findProductIdById(21)).thenReturn(10)
        `when`(productRepository.findAllByIdForUpdate(listOf(10L, 12L)))
            .thenReturn(listOf(firstProduct, secondProduct))
        `when`(variantRepository.findAllByIdForUpdate(listOf(20L, 21L))).thenReturn(variants)

        assertEquals(2, service.updateStatuses(listOf(21L, 20L), ProductVariant.Status.INACTIVE))

        val writes = inOrder(productRepository, variantRepository)
        writes.verify(productRepository).findAllByIdForUpdate(listOf(10L, 12L))
        writes.verify(variantRepository).findAllByIdForUpdate(listOf(20L, 21L))
        writes.verify(variantRepository).saveAllAndFlush(variants)
        assertEquals(listOf(ProductVariant.Status.INACTIVE, ProductVariant.Status.INACTIVE), variants.map { it.status })
    }

    private fun product(status: Product.Status = Product.Status.INACTIVE) = Product(
        id = 10,
        productType = ProductType(id = 1, code = "BIKINI", name = "Bikini"),
        name = "Ocean Bikini",
        status = status,
    )

    private fun variant(
        product: Product,
        id: Long = 20,
        status: ProductVariant.Status,
    ) = ProductVariant(
        id = id,
        product = product,
        sku = "BIKINI-BLUE-M-$id",
        size = "M",
        color = "Blue",
        price = BigDecimal("29.90"),
        warehouseVolume = 5,
        status = status,
        optionSignature = "signature-$id",
    )

    private fun input(
        sku: String = "BIKINI-BLUE-M-20",
        status: ProductVariant.Status,
    ) = ProductVariantInput(
        sku = sku,
        size = if (sku.contains("-L", ignoreCase = true)) " l " else "M",
        color = "Blue",
        price = BigDecimal("29.9"),
        warehouseVolume = 5,
        status = status,
        displayOrder = 0,
        attributes = emptyList(),
    )
}
