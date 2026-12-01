package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpMethod
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.module.kotlin.jacksonObjectMapper
import top.foxball.shopmall.controller.admin.AdminProductController
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminProductService
import top.foxball.shopmall.service.ProductService
import top.foxball.shopmall.service.ProductVariantInput
import top.foxball.shopmall.service.ProductVariantService
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal

class AdminProductVariantControllerTest {
    private val adminProducts = mock(AdminProductService::class.java)
    private val products = mock(ProductService::class.java)
    private val variants = mock(ProductVariantService::class.java)
    private val access = mock(AdminAccessService::class.java)
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.standaloneSetup(AdminProductController(
            adminProducts, products, variants, access, jacksonObjectMapper(), ResponseBuilder(),
        ))
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    @AfterEach
    fun clearSecurityContext() = SecurityContextHolder.clearContext()

    @Test
    fun `stock adjustment requires an operation key and returns conflict for its reuse with changed inputs`() {
        val path = "/admin/api/products/variants/10/stock"
        mvc.perform(patch(path).param("adjustment", "5").param("reason", "Delivery"))
            .andExpect(status().isBadRequest)
        verifyNoInteractions(adminProducts)

        `when`(adminProducts.adjustStock(10, 5, "Delivery", 99, "stock-request")).thenReturn(15)
        `when`(adminProducts.adjustStock(10, 6, "Delivery", 99, "stock-request")).thenThrow(IdempotencyConflictException())

        mvc.perform(patch(path).header("Idempotency-Key", "stock-request").param("adjustment", "5").param("reason", "Delivery"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.warehouse_volume").value(15))
        mvc.perform(patch(path).header("Idempotency-Key", "stock-request").param("adjustment", "6").param("reason", "Delivery"))
            .andExpect(status().isConflict)
    }

    @Test
    fun `standalone SKU update requires a version before invoking the service`() {
        mvc.perform(multipart(HttpMethod.PUT, "/admin/api/products/variants/10")
            .param("sku", "SKU-10").param("color", "Black").param("price", "30.00").param("status", "ACTIVE"))
            .andExpect(status().isBadRequest)
        verifyNoInteractions(variants, access)
    }

    @Test
    fun `standalone SKU update reports conflict and returns new aggregate version after a valid retry`() {
        val input = ProductVariantInput("SKU-10", null, "Black", BigDecimal("30.00"), 0, ProductVariant.Status.ACTIVE, 0, emptyList())
        `when`(variants.update(10, 2, input)).thenThrow(ObjectOptimisticLockingFailureException(Product::class.java, 7L))
        val product = Product(id = 7, version = 4)
        val variant = ProductVariant(id = 10, product = product, sku = "SKU-10", status = ProductVariant.Status.ACTIVE)
        `when`(variants.update(10, 3, input)).thenReturn(variant)

        mvc.perform(multipart(HttpMethod.PUT, "/admin/api/products/variants/10")
            .param("version", "2").param("sku", "SKU-10").param("color", "Black")
            .param("price", "30.00").param("status", "ACTIVE"))
            .andExpect(status().isConflict)
        mvc.perform(multipart(HttpMethod.PUT, "/admin/api/products/variants/10")
            .param("version", "3").param("sku", "SKU-10").param("color", "Black")
            .param("price", "30.00").param("status", "ACTIVE"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.variant_id").value(10))
            .andExpect(jsonPath("$.data.version").value(4))
    }

    @Test
    fun `product creation rejects truncated variant JSON with field guidance`() {
        mvc.perform(multipart("/admin/api/products")
            .param("product_type_id", "3").param("name", "Twill jacket").param("variants", "["))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(
                "variants 必须是合法的 JSON 数组，每项为包含 sku、color、price、status 和 attributes 等字段的 SKU 对象",
            ))
        verifyNoInteractions(products)
    }

    @Test
    fun `product update rejects valid array followed by more JSON`() {
        mvc.perform(multipart(HttpMethod.PUT, "/admin/api/products/7")
            .param("version", "2").param("name", "Twill jacket").param("status", "ACTIVE")
            .param("tag_ids", "[] []").param("variants", "[]"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value("tag_ids 必须是合法的 JSON 数组，每项为标签整数 ID"))
        verifyNoInteractions(products)
    }

    @Test
    fun `standalone SKU creation rejects an object as attributes`() {
        mvc.perform(multipart("/admin/api/products/7/variants")
            .param("sku", "SKU-10").param("color", "Black").param("price", "30.00").param("attributes", "{}"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value("attributes 必须是合法的 JSON 数组，每项为包含 code 和 value 的属性对象"))
        verifyNoInteractions(variants)
    }

    @Test
    fun `standalone SKU update rejects a null attribute entry`() {
        mvc.perform(multipart(HttpMethod.PUT, "/admin/api/products/variants/10")
            .param("version", "2").param("sku", "SKU-10").param("color", "Black").param("price", "30.00")
            .param("status", "ACTIVE").param("attributes", "[null]"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value("attributes 必须是合法的 JSON 数组，每项为包含 code 和 value 的属性对象"))
        verifyNoInteractions(variants)
    }

    @Test
    fun `variant list includes its aggregate version and keeps display ordering`() {
        val product = Product(id = 7, version = 3)
        product.addVariant(ProductVariant(id = 12, sku = "SKU-12", displayOrder = 2))
        product.addVariant(ProductVariant(id = 10, sku = "SKU-10", displayOrder = 1))
        `when`(products.getAdmin(7)).thenReturn(product)

        mvc.perform(get("/admin/api/products/7/variants"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.version").value(3))
            .andExpect(jsonPath("$.data.list[0].id").value(10))
            .andExpect(jsonPath("$.data.list[1].id").value(12))
        verifyNoInteractions(variants)
    }
}
