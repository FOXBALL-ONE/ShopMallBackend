package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.controller.admin.AdminCustomerReviewController
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ReviewStatus
import top.foxball.shopmall.handler.CustomerReviewVersionConflictException
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.CustomerReviewContentVersion
import top.foxball.shopmall.service.CustomerReviewService
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.shared.ResponseBuilder

class CustomerReviewPaginationControllerTest {
    private val reviews = mock(CustomerReviewService::class.java)
    private val users = mock(UserService::class.java)
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        val adminAccess = mock(AdminAccessService::class.java)
        mvc = MockMvcBuilders.standaloneSetup(
            CustomerReviewController(reviews, adminAccess, ResponseBuilder()),
            AdminCustomerReviewController(reviews, adminAccess, users, ResponseBuilder()),
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(7L, null)
    }

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `public review list returns a bounded first page by default and accepts the next page`() {
        val first = PageRequest.of(0, 24)
        val second = PageRequest.of(1, 24)
        `when`(reviews.pagePublishedByProduct(42, first))
            .thenReturn(PageImpl((25L downTo 2L).map { review(it) }, first, 25))
        `when`(reviews.pagePublishedByProduct(42, second))
            .thenReturn(PageImpl(listOf(review(1)), second, 25))

        mvc.perform(get("/api/products/42/reviews"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list.length()").value(24))
            .andExpect(jsonPath("$.data.list[0].id").value(25))
            .andExpect(jsonPath("$.data.list[0].content_version").doesNotExist())
            .andExpect(jsonPath("$.data.pagination.page").value(1))
            .andExpect(jsonPath("$.data.pagination.size").value(24))
            .andExpect(jsonPath("$.data.pagination.total_items").value(25))
            .andExpect(jsonPath("$.data.pagination.total_pages").value(2))

        mvc.perform(get("/api/products/42/reviews").param("page", "2"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list.length()").value(1))
            .andExpect(jsonPath("$.data.list[0].id").value(1))
            .andExpect(jsonPath("$.data.pagination.page").value(2))
    }

    @Test
    fun `admin review list pages independently and renders a missing author consistently`() {
        val first = PageRequest.of(0, 24)
        val second = PageRequest.of(1, 24)
        `when`(reviews.pageForAdmin(first))
            .thenReturn(PageImpl((25L downTo 2L).map { review(it, ReviewStatus.PENDING) }, first, 25))
        `when`(reviews.pageForAdmin(second))
            .thenReturn(PageImpl(listOf(review(1, ReviewStatus.HIDDEN)), second, 25))
        `when`(users.getUsernamesByIds(listOf(17L))).thenReturn(emptyMap())

        mvc.perform(get("/admin/api/customer-reviews"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list.length()").value(24))
            .andExpect(jsonPath("$.data.list[0].status").value("PENDING"))
            .andExpect(jsonPath("$.data.list[0].content_version").value(CustomerReviewContentVersion.of(review(25))))
            .andExpect(jsonPath("$.data.list[0].customer_username").value("已删除用户"))
            .andExpect(jsonPath("$.data.pagination.page").value(1))
            .andExpect(jsonPath("$.data.pagination.size").value(24))
            .andExpect(jsonPath("$.data.pagination.total_items").value(25))
            .andExpect(jsonPath("$.data.pagination.total_pages").value(2))

        mvc.perform(get("/admin/api/customer-reviews").param("page", "2").param("size", "24"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list.length()").value(1))
            .andExpect(jsonPath("$.data.list[0].status").value("HIDDEN"))
            .andExpect(jsonPath("$.data.pagination.page").value(2))
    }

    @Test
    fun `admin review detail and moderation expose the same viewed content version`() {
        val pending = review(11, ReviewStatus.PENDING)
        val version = CustomerReviewContentVersion.of(pending)
        `when`(reviews.getForAdmin(11)).thenReturn(pending)
        `when`(reviews.moderate(11, version, ReviewStatus.APPROVED, null, null)).thenReturn(review(11))
        `when`(reviews.moderate(11, null, ReviewStatus.APPROVED, null, null))
            .thenThrow(CustomerReviewVersionConflictException())

        mvc.perform(get("/admin/api/customer-reviews/11"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.content_version").value(version))
        mvc.perform(put("/admin/api/customer-reviews/11/moderation").param("status", "APPROVED"))
            .andExpect(status().isConflict)
        mvc.perform(
            put("/admin/api/customer-reviews/11/moderation")
                .param("content_version", version)
                .param("status", "APPROVED"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.content_version").value(version))
            .andExpect(jsonPath("$.data.status").value("APPROVED"))
    }

    @Test
    fun `both review lists reject page zero and sizes outside one to one hundred`() {
        for (route in listOf("/api/products/42/reviews", "/admin/api/customer-reviews")) {
            mvc.perform(get(route).param("page", "0")).andExpect(status().isBadRequest)
            mvc.perform(get(route).param("size", "0")).andExpect(status().isBadRequest)
            mvc.perform(get(route).param("size", "101")).andExpect(status().isBadRequest)
        }
        verifyNoInteractions(reviews)
    }

    @Test
    fun `both review lists reject offsets beyond JPA range and accept the last supported page`() {
        val size = 100
        val lastPage = Int.MAX_VALUE / size + 1
        val routes = listOf("/api/products/42/reviews", "/admin/api/customer-reviews")
        for (route in routes) {
            mvc.perform(get(route).param("page", (lastPage + 1).toString()).param("size", size.toString()))
                .andExpect(status().isBadRequest)
        }
        verifyNoInteractions(reviews)

        val request = PageRequest.of(lastPage - 1, size)
        `when`(reviews.pagePublishedByProduct(42, request)).thenReturn(Page.empty(request))
        `when`(reviews.pageForAdmin(request)).thenReturn(Page.empty(request))
        `when`(users.getUsernamesByIds(emptyList())).thenReturn(emptyMap())
        for (route in routes) {
            mvc.perform(get(route).param("page", lastPage.toString()).param("size", size.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.pagination.page").value(lastPage))
        }
    }

    private fun review(id: Long, status: ReviewStatus = ReviewStatus.APPROVED): CustomerReview =
        CustomerReview(id = id, product = Product(id = 42), customerId = 17, content = "Fixture", status = status)
}
