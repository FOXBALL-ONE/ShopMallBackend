package top.foxball.shopmall.service

import org.mockito.Mockito.mock
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductImageSummary
import top.foxball.shopmall.repository.ProductListRow
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductStockAdjustmentRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantListAggregate
import top.foxball.shopmall.repository.AdminProductVariantListRow
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import java.math.BigDecimal
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdminProductServiceImplTest {
    private val productRepository = mock(ProductRepository::class.java)
    private val variantRepository = mock(ProductVariantRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
    private val stockAdjustmentRepository = mock(ProductStockAdjustmentRepository::class.java)
    private val productTypeRepository = mock(ProductTypeRepository::class.java)
    private val shoppingCartRepository = mock(ShoppingCartRepository::class.java)
    private val service = AdminProductServiceImpl(
        productRepository, variantRepository, orderItemRepository, stockAdjustmentRepository, productTypeRepository,
        shoppingCartRepository, mock(AdminAccessService::class.java), mock(OutboxEventRepository::class.java),
    )

    @Test
    fun `listing returns scalar summary and SKU aggregates without initializing product collections`() {
        val product = Product(id = 10, name = "Summer Dress", status = Product.Status.ACTIVE)
        val row = object : ProductListRow {
            override val id = 10L
            override val version = 2L
            override val productType = "DRESS"
            override val productTypeId = 1L
            override val categoryId = 4L
            override val name = "Summer Dress"
            override val status = Product.Status.ACTIVE
            override val deletedAt = null
            override val videoUrl = null
            override val score = 4.0f
            override val createdAt = null
            override val updatedAt = null
        }
        val aggregate = object : ProductVariantListAggregate {
            override val productId = 10L
            override val variantCount = 3L
            override val activeVariantCount = 2L
            override val minimumPrice = BigDecimal("49.90")
            override val totalStock = 12L
            override val totalSales = 8L
            override val lowStockVariantCount = 1L
        }
        val specificationExecutor = productRepository as JpaSpecificationExecutor<Product>
        `when`(specificationExecutor.findAll(any(), org.mockito.ArgumentMatchers.eq(PageRequest.of(0, 100))))
            .thenReturn(PageImpl(listOf(product)))
        `when`(productRepository.findListRowsByIds(listOf(10))).thenReturn(listOf(row))
        `when`(productRepository.findImageSummariesByProductIds(listOf(10))).thenReturn(emptyList<ProductImageSummary>())
        `when`(variantRepository.findAdminListRowsByProductIds(listOf(10))).thenReturn(emptyList<AdminProductVariantListRow>())
        `when`(variantRepository.findListAggregatesByProductIds(listOf(10), lowStockThreshold = 10))
            .thenReturn(listOf(aggregate))

        val result = service.list(
            productType = null,
            status = null,
            deleted = null,
            keyword = null,
            lowStock = false,
            lowStockThreshold = 10,
            sortBy = AdminProductService.SortBy.UPDATED_AT,
            ascending = false,
            page = 0,
            size = 100,
        )

        assertEquals(1, result.content.size)
        assertEquals(3L, result.content.single().variantCount)
        assertEquals(2L, result.content.single().activeVariantCount)
        assertEquals(BigDecimal("49.90"), result.content.single().minimumPrice)
        assertEquals(0, result.content.single().variants.size)
        verify(productRepository).findListRowsByIds(listOf(10))
        verify(productRepository).findImageSummariesByProductIds(listOf(10))
        verify(variantRepository).findListAggregatesByProductIds(listOf(10), lowStockThreshold = 10)
    }

    @Test
    fun `publishing a product locks it and requires an active variant`() {
        val product = Product(
            id = 10,
            productType = ProductType(id = 1, code = "DRESS", name = "Dress"),
            name = "Summer Dress",
            status = Product.Status.INACTIVE,
        )
        `when`(productRepository.findByIdForUpdate(10)).thenReturn(product)
        `when`(
            variantRepository.countByProduct_IdAndStatus(10, ProductVariant.Status.ACTIVE),
        ).thenReturn(0)

        assertFailsWith<ParamErrorException> {
            service.updateStatus(10, Product.Status.ACTIVE)
        }

        verify(productRepository).findByIdForUpdate(10)
        verify(productRepository, never()).saveAndFlush(product)
    }

    @Test
    fun `historical product reference rejects the entire deletion batch before related cleanup`() {
        val first = deletedProduct(10)
        val second = deletedProduct(20)
        val variant = ProductVariant(id = 21, product = second)
        second.addVariant(variant)
        stubProductTypes(10, 20)
        `when`(variantRepository.findAllByProductIdsForUpdate(listOf(10, 20))).thenReturn(listOf(variant))
        `when`(productRepository.findAllByIdForUpdate(listOf(10, 20))).thenReturn(listOf(first, second))
        `when`(orderItemRepository.existsByProductIdIn(listOf(10, 20))).thenReturn(true)

        val error = assertFailsWith<ParamErrorException> { service.permanentlyDelete(listOf(20, 10, 20)) }

        assertTrue(error.message.orEmpty().contains("历史订单"))
        val sequence = inOrder(variantRepository, productRepository, productTypeRepository, orderItemRepository, shoppingCartRepository)
        sequence.verify(productRepository).findProductTypeIdById(10)
        sequence.verify(productRepository).findProductTypeIdById(20)
        sequence.verify(productTypeRepository).findByIdForUpdate(1)
        sequence.verify(productRepository).findAllByIdForUpdate(listOf(10, 20))
        sequence.verify(variantRepository).findAllByProductIdsForUpdate(listOf(10, 20))
        sequence.verify(orderItemRepository).existsByProductIdIn(listOf(10, 20))
        verifyNoMoreInteractions(productRepository, orderItemRepository)
    }

    @Test
    fun `historical SKU reference independently prevents permanent deletion`() {
        val product = deletedProduct(10)
        val variant = ProductVariant(id = 21, product = product)
        product.addVariant(variant)
        stubProductTypes(10)
        `when`(variantRepository.findAllByProductIdsForUpdate(listOf(10))).thenReturn(listOf(variant))
        `when`(productRepository.findAllByIdForUpdate(listOf(10))).thenReturn(listOf(product))
        `when`(orderItemRepository.existsByVariantIdIn(listOf(21))).thenReturn(true)

        assertFailsWith<ParamErrorException> { service.permanentlyDelete(listOf(10)) }

        verify(productRepository).findProductTypeIdById(10)
        verify(productRepository).findAllByIdForUpdate(listOf(10))
        verifyNoMoreInteractions(productRepository)
    }

    @Test
    fun `unreferenced products lock types then products and SKUs before checking references and deleting`() {
        val first = deletedProduct(10)
        val second = deletedProduct(20)
        val firstVariant = ProductVariant(id = 31, product = first)
        val secondVariant = ProductVariant(id = 21, product = second)
        first.addVariant(firstVariant)
        second.addVariant(secondVariant)
        stubProductTypes(10, 20)
        `when`(variantRepository.findAllByProductIdsForUpdate(listOf(10, 20)))
            .thenReturn(listOf(secondVariant, firstVariant))
        `when`(productRepository.findAllByIdForUpdate(listOf(10, 20))).thenReturn(listOf(first, second))

        assertEquals(2, service.permanentlyDelete(listOf(20, 10, 20)))

        val sequence = inOrder(variantRepository, productRepository, productTypeRepository, orderItemRepository, shoppingCartRepository)
        sequence.verify(productRepository).findProductTypeIdById(10)
        sequence.verify(productRepository).findProductTypeIdById(20)
        sequence.verify(productTypeRepository).findByIdForUpdate(1)
        sequence.verify(productRepository).findAllByIdForUpdate(listOf(10, 20))
        sequence.verify(variantRepository).findAllByProductIdsForUpdate(listOf(10, 20))
        sequence.verify(orderItemRepository).existsByProductIdIn(listOf(10, 20))
        sequence.verify(orderItemRepository).existsByVariantIdIn(listOf(21, 31))
        sequence.verify(shoppingCartRepository).lockCartIdsByProductIdsForUpdate(listOf(10, 20))
        sequence.verify(productRepository).deleteCartItemsForProducts(listOf(10, 20))
        sequence.verify(productRepository).deleteReviewsForProducts(listOf(10, 20))
        sequence.verify(productRepository).deleteAll(listOf(first, second))
    }

    @Test
    fun `historical product reference remains protected when its SKU is already missing`() {
        val product = deletedProduct(10)
        stubProductTypes(10)
        `when`(productRepository.findAllByIdForUpdate(listOf(10))).thenReturn(listOf(product))
        `when`(orderItemRepository.existsByProductIdIn(listOf(10))).thenReturn(true)

        val error = assertFailsWith<ParamErrorException> { service.permanentlyDelete(listOf(10)) }

        assertTrue(error.message.orEmpty().contains("历史订单"))
        verify(productRepository).findProductTypeIdById(10)
        verify(productRepository).findAllByIdForUpdate(listOf(10))
        verifyNoMoreInteractions(productRepository)
        verify(orderItemRepository).existsByProductIdIn(listOf(10))
        verifyNoMoreInteractions(orderItemRepository)
    }

    @Test
    fun `empty permanent deletion does not query or modify any data`() {
        assertEquals(0, service.permanentlyDelete(emptyList()))

        verifyNoInteractions(
            productRepository, variantRepository, orderItemRepository, stockAdjustmentRepository, productTypeRepository,
            shoppingCartRepository,
        )
    }

    private fun stubProductTypes(vararg ids: Long) {
        ids.forEach { `when`(productRepository.findProductTypeIdById(it)).thenReturn(1L) }
        `when`(productTypeRepository.findByIdForUpdate(1))
            .thenReturn(ProductType(id = 1, code = "DRESS", name = "Dress"))
    }

    private fun deletedProduct(id: Long) = Product(
        id = id,
        productType = ProductType(id = 1, code = "DRESS", name = "Dress"),
        name = "Archived dress $id",
        status = Product.Status.INACTIVE,
        deletedAt = LocalDateTime.of(2026, 11, 21, 12, 0),
    )
}
