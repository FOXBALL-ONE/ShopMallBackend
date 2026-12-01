package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ReviewStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.CustomerReviewVersionConflictException
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest(showSql = false, properties = ["shopmall.support.role-source=environment", "SUPPORT_STAFF_ACCOUNTS="])
@ActiveProfiles("test")
@Import(
    CustomerReviewServiceImpl::class,
    UserServiceImpl::class,
    SupportRoleAuthorizationStore::class,
    AdminAccessService::class,
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CustomerReviewScoreIntegrationTest @Autowired constructor(
    private val reviews: CustomerReviewService,
    private val users: UserService,
    private val userRepository: UserRepository,
    private val products: ProductRepository,
    private val productTypes: ProductTypeRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @MockitoBean
    private lateinit var fileService: FileService

    @MockitoBean
    private lateinit var loginTokenAuthentication: LoginTokenAuthentication

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    @Test
    fun `single and batch account purge recalculate every affected product and roll back with account cleanup`() {
        val departing = createCustomer("score-purge-departing")
        val batchMember = createCustomer("score-purge-batch")
        val retained = createCustomer("score-purge-retained")
        val shared = createProduct("score-purge-shared")
        val sole = createProduct("score-purge-sole")
        val pendingOnly = createProduct("score-purge-pending")
        val departingReview = submit(departing, shared, 1)
        val batchReview = submit(batchMember, shared, 3)
        val retainedReview = submit(retained, shared, 5)
        val soleReview = submit(batchMember, sole, 2)
        val pendingReview = submit(batchMember, pendingOnly, 4)
        listOf(departingReview, batchReview, retainedReview, soleReview).forEach {
            assertNotNull(reviews.moderate(it, viewedVersion(it), ReviewStatus.APPROVED, null, null))
        }

        assertTrue(users.deleteUserById(departing))
        assertTrue(users.purgeUserById(departing))
        assertEquals(4f, products.findById(shared).orElseThrow().score)
        assertNull(reviews.getForAdmin(departingReview))

        val additional = createCustomer("score-purge-other")
        val batch = listOf(batchMember, additional)
        assertTrue(users.deleteUsersByIds(batch))
        doThrow(IllegalStateException("Simulated file cleanup failure")).doNothing()
            .`when`(fileService).deleteAllByOwnerIds(batch)
        assertFailsWith<IllegalStateException> { users.purgeUsersByIds(batch) }
        assertTrue(userRepository.existsById(batchMember))
        assertNotNull(reviews.getForAdmin(batchReview))
        assertEquals(4f, products.findById(shared).orElseThrow().score)
        assertEquals(2f, products.findById(sole).orElseThrow().score)

        assertTrue(users.purgeUsersByIds(batch))
        assertFalse(userRepository.existsById(batchMember))
        assertFalse(userRepository.existsById(additional))
        assertNull(reviews.getForAdmin(batchReview))
        assertNull(reviews.getForAdmin(soleReview))
        assertNull(reviews.getForAdmin(pendingReview))
        assertEquals(listOf(retainedReview), reviews.listPublishedByProduct(shared).map { it.id })
        assertEquals(5f, products.findById(shared).orElseThrow().score)
        assertNull(products.findById(sole).orElseThrow().score)
        assertNull(products.findById(pendingOnly).orElseThrow().score)
    }

    @Test
    fun `concurrent approvals recalculate from committed reviews even when the first leaves the mean unchanged`() {
        val productId = createProduct("score-concurrent")
        val baseline = submit(createCustomer("score-baseline"), productId, 3)
        val sameRating = submit(createCustomer("score-same"), productId, 3)
        val higherRating = submit(createCustomer("score-higher"), productId, 5)
        assertNotNull(reviews.moderate(baseline, viewedVersion(baseline), ReviewStatus.APPROVED, null, null))

        val firstVersion = viewedVersion(sameRating)
        val secondVersion = viewedVersion(higherRating)
        overlapModeration(
            first = { reviews.moderate(sameRating, firstVersion, ReviewStatus.APPROVED, null, null) },
            second = { reviews.moderate(higherRating, secondVersion, ReviewStatus.APPROVED, null, null) },
        )

        assertEquals(listOf(3, 3, 5), reviews.listPublishedByProduct(productId).map { it.rating }.sorted())
        val next = reviews.pagePublishedByProduct(productId, PageRequest.of(1, 2))
        assertEquals(3L, next.totalElements)
        assertEquals(listOf(baseline), next.content.map { it.id })
        assertEquals(11f / 3f, products.findById(productId).orElseThrow().score)
    }

    @Test
    fun `concurrent moderation of one review preserves both independently changed fields`() {
        val productId = createProduct("score-shared-edit")
        val customerId = createCustomer("score-shared-author")
        val reviewId = submit(customerId, productId, 3)
        val version = viewedVersion(reviewId)
        assertNotNull(reviews.moderate(reviewId, version, ReviewStatus.APPROVED, null, null))

        overlapModeration(
            first = { reviews.moderate(reviewId, version, ReviewStatus.APPROVED, true, null) },
            second = { reviews.moderate(reviewId, version, ReviewStatus.APPROVED, null, "Thanks for the feedback") },
        )

        val review = assertNotNull(reviews.getPublished(reviewId))
        assertTrue(review.verifiedPurchase)
        assertEquals("Thanks for the feedback", review.merchantReply)
        assertEquals(3f, products.findById(productId).orElseThrow().score)

        assertNotNull(reviews.updateByCustomer(reviewId, customerId, CustomerReview(rating = 4, content = "Updated")))
        assertNull(reviews.getPublished(reviewId))
        assertNull(products.findById(productId).orElseThrow().score)
        assertNotNull(reviews.moderate(reviewId, viewedVersion(reviewId), ReviewStatus.APPROVED, null, null))
        assertEquals(4f, products.findById(productId).orElseThrow().score)
        assertEquals(true, reviews.delete(reviewId, customerId, isAdmin = false))
        assertNull(products.findById(productId).orElseThrow().score)
    }

    @Test
    fun `publishing requires the current viewed content and leaves pending review and score intact on conflict`() {
        val productId = createProduct("score-reviewed-content")
        val customerId = createCustomer("score-reviewed-author")
        val reviewId = submit(customerId, productId, 3)
        val oldVersion = viewedVersion(reviewId)
        val edited = CustomerReview(rating = 5, title = "Updated fit", content = "Updated description")
        val executor = Executors.newSingleThreadExecutor()
        val moderationStarted = CountDownLatch(1)
        try {
            val moderation = assertNotNull(transactions.execute {
                assertNotNull(reviews.updateByCustomer(reviewId, customerId, edited))
                executor.submit<CustomerReview?> {
                    moderationStarted.countDown()
                    reviews.moderate(reviewId, oldVersion, ReviewStatus.APPROVED, true, "Merchant reply")
                }.also {
                    assertTrue(moderationStarted.await(5, SECONDS))
                    assertFailsWith<TimeoutException> { it.get(300, MILLISECONDS) }
                }
            })
            assertIs<CustomerReviewVersionConflictException>(
                assertFailsWith<ExecutionException> { moderation.get(5, SECONDS) }.cause,
            )
        } finally {
            executor.shutdownNow()
        }
        assertFailsWith<CustomerReviewVersionConflictException> {
            reviews.moderate(reviewId, null, ReviewStatus.APPROVED, true, "Merchant reply")
        }
        val pending = assertNotNull(reviews.getForAdmin(reviewId))
        assertEquals(ReviewStatus.PENDING, pending.status)
        assertEquals(edited.content, pending.content)
        assertEquals(false, pending.verifiedPurchase)
        assertNull(pending.merchantReply)
        assertNull(reviews.getPublished(reviewId))
        assertNull(products.findById(productId).orElseThrow().score)

        assertNotNull(reviews.moderate(reviewId, viewedVersion(reviewId), ReviewStatus.APPROVED, null, null))
        assertEquals(edited.content, reviews.getPublished(reviewId)?.content)
        assertEquals(5f, products.findById(productId).orElseThrow().score)

        assertNotNull(reviews.moderate(reviewId, null, ReviewStatus.HIDDEN, null, null))
        assertNull(reviews.getPublished(reviewId))
        assertNull(products.findById(productId).orElseThrow().score)
    }

    private fun viewedVersion(reviewId: Long): String =
        CustomerReviewContentVersion.of(assertNotNull(reviews.getForAdmin(reviewId)))

    private fun overlapModeration(first: () -> CustomerReview?, second: () -> CustomerReview?) {
        val executor = Executors.newSingleThreadExecutor()
        val secondStarted = CountDownLatch(1)
        try {
            val pending = assertNotNull(transactions.execute {
                assertNotNull(first())
                executor.submit<CustomerReview?> {
                    secondStarted.countDown()
                    second()
                }.also {
                    assertTrue(secondStarted.await(5, SECONDS))
                    assertFailsWith<TimeoutException> { it.get(300, MILLISECONDS) }
                }
            })
            assertNotNull(pending.get(5, SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    private fun createProduct(key: String): Long {
        val type = productTypes.saveAndFlush(ProductType(code = key.replace('-', '_').uppercase(), name = key))
        val product = Product(productType = type, name = key, status = Product.Status.ACTIVE)
        product.addVariant(
            ProductVariant(
                sku = key,
                color = "Blue",
                price = BigDecimal("39.90"),
                warehouseVolume = 5,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = key,
            ),
        )
        return requireNotNull(products.saveAndFlush(product).id)
    }

    private fun createCustomer(key: String): Long = requireNotNull(
        userRepository.saveAndFlush(User(username = key, email = "$key@example.test")).id,
    )

    private fun submit(customerId: Long, productId: Long, rating: Int): Long =
        requireNotNull(reviews.create(customerId, productId, CustomerReview(rating = rating, content = "Review $rating"))?.id)
}
