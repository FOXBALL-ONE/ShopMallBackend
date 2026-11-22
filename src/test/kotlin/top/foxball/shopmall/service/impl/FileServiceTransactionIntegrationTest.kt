package top.foxball.shopmall.service.impl

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.FileConfig
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.service.FileService
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@DataJpaTest
@ActiveProfiles("test")
@Import(FileServiceImpl::class, FileConfig::class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FileServiceTransactionIntegrationTest @Autowired constructor(
    private val fileService: FileService,
    private val fileRepository: StoredFileRepository,
    private val productRepository: ProductRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)
    private val storagePath get() = requireNotNull(storageRoot)

    @Test
    fun `keeps metadata and file on outer rollback and removes both on commit`() {
        val file = upload()
        val path = storagePath.resolve(file.relativePath)

        transaction.executeWithoutResult {
            fileService.delete(file.ownerId, file.id)
            assertFalse(fileRepository.existsById(file.id))
            assertFalse(Files.exists(path))
            it.setRollbackOnly()
        }

        assertTrue(fileRepository.existsById(file.id))
        assertTrue(Files.isRegularFile(path))

        fileService.delete(file.ownerId, file.id)
        assertFalse(fileRepository.existsById(file.id))
        assertFalse(Files.exists(path))
    }

    @Test
    fun `checks live and snapshot media references by file id`() {
        val image = upload()
        val video = upload()
        val historical = upload()
        val unrelated = upload()
        val suffix = UUID.randomUUID().toString().take(8).uppercase()
        val type = productTypeRepository.saveAndFlush(ProductType(code = "MEDIA_$suffix", name = "Media"))
        val product = productRepository.saveAndFlush(
            Product(
                name = "Media fixture",
                productType = type,
                images = mutableListOf(
                    ProductImage("https://files.example.test/api/product-images/${image.id.toString().uppercase()}?signature=abc", primary = true),
                    ProductImage("https://files.example.test/api/product-images/${unrelated.id}/extra"),
                ),
                videoUrl = "https://files.example.test/api/product-videos/${video.id}",
            ).apply {
                addVariant(
                    ProductVariant(
                        sku = "MEDIA-$suffix",
                        color = "Blue",
                        price = BigDecimal.ONE,
                        optionSignature = suffix,
                    ),
                )
            },
        )
        val order = orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = "MEDIA-$suffix",
                customerId = 42,
                shippingAddress = OrderShippingAddress(
                    name = "Customer",
                    phone = "+12025550123",
                    country = "US",
                    city = "Austin",
                    address1 = "1 Test Street",
                ),
            ),
        )
        orderItemRepository.saveAndFlush(
            OrderItem(
                order = order,
                productId = requireNotNull(product.id),
                variantId = requireNotNull(product.variants.single().id),
                sku = "MEDIA-$suffix",
                productSnapshot = """
                    {
                      "primaryImage" : "https://old.example.test/api/product-images/${historical.id}?signature=abc",
                      "name" : "Reference ${unrelated.id}"
                    }
                """.trimIndent(),
            ),
        )

        val fileIds = listOf(image.id, video.id, historical.id, unrelated.id)
        assertEquals(setOf(image.id, video.id, historical.id), fileRepository.findReferencedProductMediaIds(fileIds))
        assertFailsWith<ForbiddenException> { fileService.delete(historical.ownerId, historical.id) }
        assertTrue(Files.isRegularFile(storagePath.resolve(historical.relativePath)))
        fileService.delete(unrelated.ownerId, unrelated.id)
        assertFalse(Files.exists(storagePath.resolve(unrelated.relativePath)))
    }

    private fun upload() = fileService.upload(
        ownerId = 42,
        files = listOf(MockMultipartFile("files", "file.png", "image/png", byteArrayOf(1))),
    ).single().file

    companion object {
        @JvmField
        @TempDir
        var storageRoot: Path? = null

        @JvmStatic
        @DynamicPropertySource
        fun fileProperties(registry: DynamicPropertyRegistry) {
            registry.add("shopmall.file.storage-path") { requireNotNull(storageRoot).toString() }
        }
    }
}
