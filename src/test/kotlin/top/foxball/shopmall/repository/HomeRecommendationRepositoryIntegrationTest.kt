package top.foxball.shopmall.repository

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Tag
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest
@ActiveProfiles("test")
@MockitoBean(name = "redisMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@Transactional
class HomeRecommendationRepositoryIntegrationTest {
    @Autowired
    private lateinit var productRepository: ProductRepository

    @Autowired
    private lateinit var productTypeRepository: ProductTypeRepository

    @Autowired
    private lateinit var planRepository: HomeRecommendationPlanRepository

    @Autowired
    private lateinit var tagRepository: TagRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `channel lock serializes independent transactions before any active plan row exists`() {
        val channel = HomeRecommendationPlan.Channel.CUSTOMER_WEB
        val transaction = TransactionTemplate(transactionManager)
        val firstAcquired = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntering = CountDownLatch(1)
        val secondAcquired = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val first = executor.submit {
                transaction.executeWithoutResult {
                    planRepository.lockChannel(channel)
                    firstAcquired.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(firstAcquired.await(5, TimeUnit.SECONDS))
            val second = executor.submit {
                transaction.executeWithoutResult {
                    secondEntering.countDown()
                    planRepository.lockChannel(channel)
                    secondAcquired.countDown()
                }
            }
            assertTrue(secondEntering.await(5, TimeUnit.SECONDS))
            assertFalse(secondAcquired.await(200, TimeUnit.MILLISECONDS))

            releaseFirst.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(0L, secondAcquired.count)
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `best seller candidates are ordered by summed variant sales and exclude unsellable products`() {
        val productType = productTypeRepository.saveAndFlush(ProductType(code = "REC_TEST", name = "Recommendation test"))
        val lowerSeller = productRepository.saveAndFlush(product(productType, "Lower seller", "LOW", sales = listOf(4, 5)))
        val bestSeller = productRepository.saveAndFlush(product(productType, "Best seller", "BEST", sales = listOf(20)))
        productRepository.saveAndFlush(product(productType, "Inactive product", "INACTIVE", sales = listOf(100)).apply {
            status = Product.Status.INACTIVE
        })
        productRepository.saveAndFlush(product(productType, "No image", "NOIMAGE", sales = listOf(100)).apply {
            images.clear()
        })
        productRepository.saveAndFlush(product(productType, "No stock", "NOSTOCK", sales = listOf(100), stock = 0))
        productRepository.saveAndFlush(product(productType, "Deleted", "DELETED", sales = listOf(100)).apply {
            deletedAt = LocalDateTime.of(2026, 8, 11, 12, 0)
        })

        val candidates = productRepository.findBestSellerRecommendationCandidates(
            Product.Status.ACTIVE,
            ProductVariant.Status.ACTIVE,
            1,
            null,
            null,
            null,
            PageRequest.of(0, 20),
        )

        assertEquals(listOf(bestSeller.id, lowerSeller.id), candidates.map(Product::id))
    }

    @Test
    fun `high rated candidates use active variant sales as the score tie break`() {
        val productType = productTypeRepository.saveAndFlush(ProductType(code = "REC_RATED", name = "Rated recommendation test"))
        val lowerSeller = productRepository.saveAndFlush(
            product(productType, "Lower rated seller", "RATED-LOW", sales = listOf(4, 5)).apply { score = 4.8f },
        )
        val higherSeller = productRepository.saveAndFlush(
            product(productType, "Higher rated seller", "RATED-HIGH", sales = listOf(20)).apply { score = 4.8f },
        )

        val candidates = productRepository.findHighRatedRecommendationCandidates(
            Product.Status.ACTIVE,
            ProductVariant.Status.ACTIVE,
            1,
            null,
            productType.code,
            null,
            PageRequest.of(0, 20),
        )

        assertEquals(listOf(higherSeller.id, lowerSeller.id), candidates.map(Product::id))
    }

    @Test
    fun `automatic recommendation queries match only active tag filters`() {
        val type = productTypeRepository.saveAndFlush(ProductType(code = "REC_TAGS", name = "Recommendation tags"))
        val active = tagRepository.saveAndFlush(Tag(name = "Enabled recommendation tag", active = true))
        val inactive = tagRepository.saveAndFlush(Tag(name = "Disabled recommendation tag", active = false))
        val selected = productRepository.saveAndFlush(product(type, "Matching", "REC-MATCH", listOf(10)).apply {
            tags.addAll(listOf(active, inactive))
        })
        productRepository.saveAndFlush(product(type, "Unfiltered", "REC-OTHER", listOf(20)))

        val productStatus = Product.Status.ACTIVE
        val variantStatus = ProductVariant.Status.ACTIVE
        val firstPage = PageRequest.of(0, 20)
        val createdAfter = LocalDateTime.now().minusDays(1)
        for (tag in listOf(active, inactive)) {
            val matches = listOf(
                productRepository.findLatestRecommendationCandidates(productStatus, variantStatus, 1, null, type.code, tag.id, firstPage),
                productRepository.findNewArrivalRecommendationCandidates(
                    productStatus, variantStatus, 1, null, type.code, tag.id, createdAfter, firstPage,
                ),
                productRepository.findBestSellerRecommendationCandidates(productStatus, variantStatus, 1, null, type.code, tag.id, firstPage),
                productRepository.findHighRatedRecommendationCandidates(productStatus, variantStatus, 1, null, type.code, tag.id, firstPage),
            )
            val expectedIds = if (tag.active) listOf(selected.id) else emptyList()
            matches.forEach { assertEquals(expectedIds, it.map(Product::id)) }
        }
    }

    @Test
    fun `current plan includes effective from and excludes effective until boundaries`() {
        val currentTime = LocalDateTime.of(2026, 8, 12, 12, 0)
        val current = planRepository.saveAndFlush(
            HomeRecommendationPlan(
                name = "Current",
                status = HomeRecommendationPlan.Status.PUBLISHED,
                effectiveFrom = currentTime,
                effectiveUntil = currentTime.plusDays(1),
                createdBy = 99,
                updatedBy = 99,
            ),
        )
        planRepository.saveAndFlush(
            HomeRecommendationPlan(
                name = "Expired at boundary",
                status = HomeRecommendationPlan.Status.PUBLISHED,
                effectiveFrom = currentTime.minusDays(1),
                effectiveUntil = currentTime,
                createdBy = 99,
                updatedBy = 99,
            ),
        )

        val plans = planRepository.findCurrent(
            HomeRecommendationPlan.Channel.CUSTOMER_WEB,
            HomeRecommendationPlan.Status.PUBLISHED,
            currentTime,
            PageRequest.of(0, 10),
        )

        assertEquals(listOf(current.id), plans.map(HomeRecommendationPlan::id))
    }

    @Test
    fun `current candidates keep the published fallback when multiple schedules are effective`() {
        val currentTime = LocalDateTime.of(2026, 8, 12, 12, 0)
        val published = planRepository.saveAndFlush(
            HomeRecommendationPlan(
                name = "Published fallback",
                status = HomeRecommendationPlan.Status.PUBLISHED,
                effectiveFrom = currentTime.minusDays(2),
                createdBy = 99,
                updatedBy = 99,
                publishedAt = currentTime.minusDays(2),
            ),
        )
        val olderScheduled = planRepository.saveAndFlush(
            HomeRecommendationPlan(
                name = "Older scheduled",
                status = HomeRecommendationPlan.Status.SCHEDULED,
                effectiveFrom = currentTime.minusHours(2),
                createdBy = 99,
                updatedBy = 99,
            ),
        )
        val newestScheduled = planRepository.saveAndFlush(
            HomeRecommendationPlan(
                name = "Newest scheduled",
                status = HomeRecommendationPlan.Status.SCHEDULED,
                effectiveFrom = currentTime.minusHours(1),
                createdBy = 99,
                updatedBy = 99,
            ),
        )

        val candidates = planRepository.findCurrentCandidates(
            HomeRecommendationPlan.Channel.CUSTOMER_WEB.name,
            currentTime,
        )

        assertEquals(setOf(published.id, newestScheduled.id), candidates.map(HomeRecommendationPlan::id).toSet())
        assertEquals(HomeRecommendationPlan.Status.PUBLISHED, candidates.single { it.id == published.id }.status)
        assertEquals(HomeRecommendationPlan.Status.SCHEDULED, candidates.single { it.id == newestScheduled.id }.status)
        assertFalse(candidates.any { it.id == olderScheduled.id })
    }

    private fun product(
        productType: ProductType,
        name: String,
        skuPrefix: String,
        sales: List<Long>,
        stock: Int = 10,
    ) = Product(
        productType = productType,
        name = name,
        status = Product.Status.ACTIVE,
        images = mutableListOf(ProductImage(url = "https://example.com/$skuPrefix.jpg", primary = true)),
    ).apply {
        sales.forEachIndexed { index, salesVolume ->
            addVariant(
                ProductVariant(
                    sku = "$skuPrefix-$index",
                    color = "Black",
                    price = BigDecimal("29.99"),
                    warehouseVolume = stock,
                    salesVolume = salesVolume,
                    status = ProductVariant.Status.ACTIVE,
                    optionSignature = "variant=$index",
                ),
            )
        }
    }
}
