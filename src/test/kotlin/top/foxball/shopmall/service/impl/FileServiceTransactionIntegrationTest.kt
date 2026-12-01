package top.foxball.shopmall.service.impl

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.util.UriComponentsBuilder
import top.foxball.shopmall.config.FileConfig
import top.foxball.shopmall.config.FileProperties
import top.foxball.shopmall.entity.jdbc.HomeRecommendationCategory
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.HomeRecommendationPlanRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.FileLinkSigner
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.ProductImageDetails
import java.net.URI
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@DataJpaTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:file-storage-transaction;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;LOCK_TIMEOUT=20000",
    "spring.datasource.hikari.maximum-pool-size=4",
])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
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
    private val userRepository: UserRepository,
    private val homePlans: HomeRecommendationPlanRepository,
    private val categories: ProductCategoryRepository,
    private val fileProperties: FileProperties,
    private val signer: FileLinkSigner,
    private val entityManager: EntityManager,
    dataSource: DataSource,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)
    private val jdbc = JdbcTemplate(dataSource)
    private val storagePath get() = requireNotNull(storageRoot)
    private val images = ProductImageServiceImpl(fileService, fileRepository, mock(AdminAccessService::class.java), fileProperties)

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

    @Test
    fun `keeps other users avatars and saved homepage category images during deletion and owner cleanup`() {
        val uploadedAvatar = uploadImage()
        val uploadedCategory = uploadImage()
        val avatar = uploadedAvatar.file
        val categoryImage = uploadedCategory.file
        val suffix = UUID.randomUUID().toString().take(8)
        val category = categories.saveAndFlush(ProductCategory(code = "file-$suffix", name = "File fixture"))
        val avatarUri = URI.create(uploadedAvatar.stableUrl)
        val avatarUrl = "${avatarUri.rawPath}?${avatarUri.rawQuery}"
        val categoryUrl = uploadedCategory.stableUrl
        transaction.executeWithoutResult {
            fileService.lockManagedImageReferences(listOf(avatarUrl, categoryUrl))
            userRepository.saveAndFlush(
                User(username = "avatar-$suffix", email = "$suffix@example.test", avatar = avatarUrl),
            )
            homePlans.saveAndFlush(
                HomeRecommendationPlan(name = "Draft category image").apply {
                    replaceCategories(listOf(HomeRecommendationCategory(categoryId = requireNotNull(category.id), imageUrl = categoryUrl)))
                },
            )
        }

        val signature = UriComponentsBuilder.fromUri(avatarUri).build().queryParams.getFirst("signature")!!
        assertTrue(images.resolve(avatar.id, signature).contains("/api/files/${avatar.id}/download"))
        assertFailsWith<ForbiddenException> { fileService.delete(avatar.ownerId, avatar.id) }
        assertFailsWith<ForbiddenException> { fileService.deleteBatch(avatar.ownerId, listOf(avatar.id, categoryImage.id)) }
        fileService.deleteAllByOwnerId(categoryImage.ownerId)
        for (file in listOf(avatar, categoryImage)) {
            assertTrue(fileRepository.existsById(file.id))
            assertTrue(Files.isRegularFile(storagePath.resolve(file.relativePath)))
        }
    }

    @Test
    fun `managed references reject incomplete addresses and files that have already been deleted`() {
        val uploaded = uploadImage()
        val file = uploaded.file
        val unsigned = uploaded.stableUrl.substringBefore('?')
        val incomplete = assertFailsWith<ParamErrorException> {
            transaction.executeWithoutResult { fileService.lockManagedImageReferences(listOf(unsigned)) }
        }
        assertEquals("请选择通过商品图片上传后返回的完整图片地址", incomplete.message)

        fileService.delete(file.ownerId, file.id)
        val missing = assertFailsWith<ParamErrorException> {
            transaction.executeWithoutResult { fileService.lockManagedImageReferences(listOf(uploaded.stableUrl)) }
        }
        assertEquals("上传图片文件不存在或已被删除", missing.message)
    }

    @Test
    fun `external URLs do not retain files while stored legacy managed references still retain them`() {
        val externalAvatar = uploadImage()
        val externalCategory = uploadImage()
        val legacy = uploadImage()
        val suffix = UUID.randomUUID().toString().take(8)
        val category = categories.saveAndFlush(ProductCategory(code = "ext-$suffix", name = "External image fixture"))
        val avatarUrl = "https://external.example.test${URI.create(externalAvatar.stableUrl).rawPath}"
        val categoryUrl = "https://cdn.example.test${URI.create(externalCategory.stableUrl).rawPath}"
        transaction.executeWithoutResult {
            fileService.lockManagedImageReferences(listOf(avatarUrl, categoryUrl))
            userRepository.saveAndFlush(User(username = "external-$suffix", email = "external-$suffix@example.test", avatar = avatarUrl))
            homePlans.saveAndFlush(HomeRecommendationPlan(name = "External category image").apply {
                replaceCategories(listOf(HomeRecommendationCategory(categoryId = requireNotNull(category.id), imageUrl = categoryUrl)))
            })
            userRepository.saveAndFlush(User(
                username = "legacy-$suffix",
                email = "legacy-$suffix@example.test",
                avatar = legacy.stableUrl.substringBefore('?'),
            ))
        }

        fileService.deleteAllByOwnerId(externalAvatar.file.ownerId)

        assertFalse(fileRepository.existsById(externalAvatar.file.id))
        assertFalse(fileRepository.existsById(externalCategory.file.id))
        assertTrue(fileRepository.existsById(legacy.file.id))
    }

    @Test
    fun `file deletion and managed avatar writes serialize in both lock orders`() {
        val retainedImage = uploadImage()
        val deletedImage = uploadImage()
        val retained = retainedImage.file
        val deleted = deletedImage.file
        val retainedUrl = retainedImage.stableUrl
        val deletedUrl = deletedImage.stableUrl
        val suffix = UUID.randomUUID().toString().take(8)

        val rejectedDeletion = afterFirstWriter(
            first = {
                fileService.lockManagedImageReferences(listOf(retainedUrl))
                userRepository.saveAndFlush(User(username = "locked-$suffix", email = "$suffix@example.test", avatar = retainedUrl))
            },
            second = { fileService.delete(retained.ownerId, retained.id) },
        )
        assertTrue(rejectedDeletion.exceptionOrNull() is ForbiddenException)
        assertTrue(fileRepository.existsById(retained.id))

        val rejectedReference = afterFirstWriter(
            first = { fileService.delete(deleted.ownerId, deleted.id) },
            second = { fileService.lockManagedImageReferences(listOf(deletedUrl)) },
        )
        assertTrue(rejectedReference.exceptionOrNull() is ParamErrorException)
        assertFalse(fileRepository.existsById(deleted.id))
    }

    @Test
    fun `reconciles interrupted deletion in both commit outcomes and retries a blocked restore`() {
        val retained = upload()
        val deleted = upload()
        val original = storagePath.resolve(retained.relativePath)
        val staging = Files.createDirectories(storagePath.resolve(".deleting"))
        val retainedStage = Files.move(original, staging.resolve("${retained.id}-${UUID.randomUUID()}"))
        val deletedStage = Files.move(
            storagePath.resolve(deleted.relativePath),
            staging.resolve("${deleted.id}-${UUID.randomUUID()}"),
        )
        fileRepository.deleteById(deleted.id)

        val restarted = FileServiceImpl(fileRepository, fileProperties, signer)
        val downloadable = restarted.openAuthorizedFile(retained)
        assertEquals(listOf<Byte>(1), downloadable.resource.inputStream.use { it.readAllBytes().toList() })
        Files.createDirectory(original)
        val cutoff = FileTime.from(Instant.now().minusSeconds(3_600))
        val logger = LoggerFactory.getLogger(FileServiceImpl::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            restarted.reconcileStorage(transaction, cutoff)
            assertTrue(appender.list.any {
                it.formattedMessage.contains("Unable to reconcile staged local file ${retained.id}")
            })
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        assertTrue(Files.isRegularFile(retainedStage))
        assertFalse(Files.exists(deletedStage))

        Files.delete(original)
        restarted.reconcileStorage(transaction, cutoff)
        assertEquals(listOf<Byte>(1), downloadable.resource.inputStream.use { it.readAllBytes().toList() })
        assertFalse(Files.exists(retainedStage))
        Files.write(original, byteArrayOf())
        assertFailsWith<ResourceNotFoundException> { restarted.openAuthorizedFile(retained) }
    }

    @Test
    fun `removes only old generated content without committed metadata`() {
        val committed = upload()
        val orphan = upload()
        val fresh = upload()
        val committedPath = storagePath.resolve(committed.relativePath)
        val orphanPath = storagePath.resolve(orphan.relativePath)
        val freshPath = storagePath.resolve(fresh.relativePath)
        val unrelated = Files.writeString(orphanPath.resolveSibling("unmanaged.txt"), "unmanaged")
        fileRepository.deleteAllById(listOf(orphan.id, fresh.id))
        val old = FileTime.from(Instant.now().minusSeconds(7_200))
        listOf(orphanPath, committedPath, unrelated).forEach { Files.setLastModifiedTime(it, old) }

        val restarted = FileServiceImpl(fileRepository, fileProperties, signer)
        restarted.reconcileStorage(transaction, FileTime.from(Instant.now().minusSeconds(3_600)))

        assertFalse(Files.exists(orphanPath))
        assertTrue(Files.isRegularFile(freshPath))
        assertTrue(Files.isRegularFile(committedPath))
        assertTrue(Files.isRegularFile(unrelated))
    }

    @Test
    fun `orphan reconciliation leaves an upload locked until its outer transaction ends`() {
        val restarted = FileServiceImpl(fileRepository, fileProperties, signer)
        val cutoff = FileTime.from(Instant.now().minusSeconds(3_600))
        val uploadedPath = requireNotNull(transaction.execute { status ->
            val uploaded = upload()
            val path = storagePath.resolve(uploaded.relativePath)
            Files.setLastModifiedTime(path, FileTime.from(Instant.now().minusSeconds(7_200)))
            CompletableFuture.runAsync { restarted.reconcileStorage(transaction, cutoff) }.get(10, TimeUnit.SECONDS)
            assertTrue(Files.isRegularFile(path))
            status.setRollbackOnly()
            path
        })
        assertFalse(Files.exists(uploadedPath))
    }

    private fun upload() = fileService.upload(
        ownerId = 42,
        files = listOf(MockMultipartFile("files", "file.png", "image/png", byteArrayOf(1))),
    ).single().file

    private fun uploadImage(): ProductImageDetails = images.upload(
        42,
        listOf(MockMultipartFile("files", "file.png", "image/png", byteArrayOf(1))),
    ).single()

    private fun afterFirstWriter(first: () -> Unit, second: () -> Unit): Result<Unit> {
        val firstSession = CompletableFuture<Int>()
        val secondSession = CompletableFuture<Int>()
        val releaseFirst = CountDownLatch(1)
        return Executors.newFixedThreadPool(2).use { workers ->
            val firstResult = workers.submit {
                transaction.executeWithoutResult {
                    val sessionId = (entityManager.createNativeQuery("select SESSION_ID()").singleResult as Number).toInt()
                    first()
                    firstSession.complete(sessionId)
                    assertTrue(releaseFirst.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                val blockerId = firstSession.get(8, TimeUnit.SECONDS)
                val secondResult = workers.submit<Result<Unit>> {
                    runCatching {
                        transaction.executeWithoutResult {
                            val sessionId = entityManager.createNativeQuery("select SESSION_ID()").singleResult as Number
                            secondSession.complete(sessionId.toInt())
                            second()
                        }
                    }
                }
                val waitingId = secondSession.get(5, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var lockWaitObserved = false
                while (System.nanoTime() < deadline && !secondResult.isDone) {
                    val blockers = jdbc.queryForList(
                        "select BLOCKER_ID from INFORMATION_SCHEMA.SESSIONS where SESSION_ID = ?",
                        Int::class.javaObjectType,
                        waitingId,
                    )
                    if (blockerId in blockers) {
                        lockWaitObserved = true
                        break
                    }
                    Thread.sleep(10)
                }
                assertTrue(lockWaitObserved, "H2 did not observe the second writer waiting for the file row")
                releaseFirst.countDown()
                firstResult.get(10, TimeUnit.SECONDS)
                secondResult.get(10, TimeUnit.SECONDS)
            } finally {
                releaseFirst.countDown()
            }
        }
    }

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
