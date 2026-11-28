package top.foxball.shopmall.config

import jakarta.servlet.http.Cookie
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.authentication.JwtService
import top.foxball.shopmall.authentication.TokenType
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.shared.RefreshTokenStore
import tools.jackson.databind.ObjectMapper
import java.util.UUID

private const val SUPPORT_USER_ID = 1000101L
private const val SUPPORT_GRANT = "4e961a0a-1f09-4a32-8e2b-851f253dc270"

@SpringBootTest(properties = [
    "SUPPORT_STAFF_ACCOUNTS=$SUPPORT_USER_ID:$SUPPORT_GRANT",
    "shopmall.cors.allowed-origin-patterns=http://localhost:8088",
])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(AdminApiSecurityIntegrationTest.AdminApiSecurityProbe::class)
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
class AdminApiSecurityIntegrationTest @Autowired constructor(
    private val mockMvc: MockMvc,
    private val jwtService: JwtService,
    private val productTypeRepository: ProductTypeRepository,
    private val userRepository: UserRepository,
    private val jdbc: JdbcTemplate,
    private val passwordEncoder: PasswordEncoder,
    private val mapper: ObjectMapper,
) {
    @MockitoBean
    private lateinit var refreshStore: RefreshTokenStore

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `anonymous request to admin api is unauthorized`() {
        mockMvc.perform(get("/admin/api/security-probe"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.status").value(401))
    }

    @Test
    fun `anonymous request to a protected customer api is unauthorized`() {
        mockMvc.perform(get("/api/support-tickets/options"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.status").value(401))
    }

    @Test
    fun `issued customer tokens lose access when the account is disabled or deleted`() {
        val accountStates = listOf(Status.ACTIVE to false, Status.INACTIVE to true, Status.DELETED to false)
        for ((accountStatus, enabled) in accountStates) {
            val userId = createUser(Role.CUSTOMER)
            val authorization = bearerToken(userId, "CUSTOMER")
            mockMvc.perform(get("/api/cart").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk)

            userRepository.saveAndFlush(userRepository.findById(userId).orElseThrow().apply {
                this.status = accountStatus
                this.enabled = enabled
            })

            mockMvc.perform(get("/api/cart").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isUnauthorized)
            mockMvc.perform(delete("/api/cart").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isUnauthorized)
            mockMvc.perform(get("/api/users/me/delivery-addresses").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isUnauthorized)
            mockMvc.perform(post("/api/orders/idempotency-keys").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isUnauthorized)
            mockMvc.perform(
                post("/api/orders")
                    .header(HttpHeaders.AUTHORIZATION, authorization)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .param("variant_ids", "1")
                    .param("quantities", "1")
                    .param("address_id", UUID.randomUUID().toString()),
            ).andExpect(status().isUnauthorized)
            mockMvc.perform(get("/api/product-types").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk)
        }
    }

    @Test
    fun `anonymous customer can read public announcements`() {
        mockMvc.perform(
            get("/api/announcements/current")
                .param("limit", "1"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items").isArray)
    }

    @Test
    fun `anonymous customer can read the checkout shipping policy`() {
        mockMvc.perform(get("/api/shipping/policy"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.eligible_destinations[0]").value("US"))
            .andExpect(jsonPath("$.data.missing_destinations[0]").value("CA"))
            .andExpect(jsonPath("$.data.missing_destinations[8]").value("FR"))
            .andExpect(jsonPath("$.data.policies.US.currency").value("USD"))
            .andExpect(jsonPath("$.data.policies.US.method").value("standard"))
            .andExpect(jsonPath("$.data.policies.US.fee").value(6.0))
            .andExpect(jsonPath("$.data.policies.US.free_shipping_threshold").value(79.0))
            .andExpect(jsonPath("$.data.policies.US.min_business_days").value(3))
            .andExpect(jsonPath("$.data.policies.US.max_business_days").value(5))
    }

    @Test
    fun `anonymous customer can read product metadata`() {
        mockMvc.perform(get("/api/product-types"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list").isArray)

        mockMvc.perform(get("/api/product-categories"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list").isArray)
    }

    @Test
    fun `admin can read attribute definitions with allowed values`() {
        val typeId = requireNotNull(productTypeRepository.findDetailedByCode("BIKINI")?.id)
        val adminId = requireNotNull(
            userRepository.findByUsername("metadata_admin")?.id ?: userRepository.saveAndFlush(
                User(
                    username = "metadata_admin",
                    email = "metadata.admin@shopmall.test",
                    password = "test-password",
                    role = Role.ADMIN,
                ),
            ).id,
        )

        mockMvc.perform(
            get("/admin/api/product-types/$typeId/attributes")
                .header("Authorization", bearerToken(userId = adminId, role = "ADMIN")),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list[0].allowed_values").isArray)
            .andExpect(jsonPath("$.data.list[0].allowed_values[0]").value("S"))
    }

    @Test
    fun `anonymous customer cannot write announcement state`() {
        mockMvc.perform(
            post("/api/announcements/999/state")
                .param("state", "SEEN"),
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.status").value(401))
    }

    @Test
    fun `customer access token cannot access admin api`() {
        mockMvc.perform(
            get("/admin/api/security-probe")
                .header("Authorization", bearerToken(userId = createUser(Role.CUSTOMER), role = "CUSTOMER")),
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.status").value(403))
    }

    @Test
    fun `admin access token authenticates on admin api`() {
        val adminId = createUser(Role.ADMIN)
        mockMvc.perform(
            get("/admin/api/security-probe")
                .header("Authorization", bearerToken(userId = adminId, role = "ADMIN")),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.user_id").value(adminId))
    }

    @Test
    fun `customer access token can access customer support ticket api`() {
        mockMvc.perform(
            get("/api/support-tickets/options")
                .header("Authorization", bearerToken(userId = createUser(Role.CUSTOMER), role = "CUSTOMER")),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.default_priority").value("LOW"))
    }

    @Test
    fun `credentialed cors exposes retry after header`() {
        mockMvc.perform(
            get("/api/support-tickets/options")
                .header("Authorization", bearerToken(userId = createUser(Role.CUSTOMER), role = "CUSTOMER"))
                .header(HttpHeaders.ORIGIN, "http://localhost:8088"),
        )
            .andExpect(status().isOk)
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, containsString("Retry-After")))
    }
    @Test
    fun `admin can read ticket options and customer tickets require the customer role`() {
        val adminId = createUser(Role.ADMIN)
        mockMvc.perform(
            get("/api/support-tickets/options")
                .header("Authorization", bearerToken(userId = adminId, role = "ADMIN")),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.default_priority").value("LOW"))

        mockMvc.perform(
            get("/api/support-tickets")
                .header("Authorization", bearerToken(userId = adminId, role = "ADMIN")),
        )
            .andExpect(status().isForbidden)
    }

    @Test
    fun `admin and support use the backstage session with isolated refresh and logout cookies`() {
        val password = "test-session-password"
        val admin = userRepository.findById(createUser(Role.ADMIN, password)).orElseThrow()
        val customer = userRepository.findById(createUser(Role.CUSTOMER, password)).orElseThrow()
        val support = userRepository.findById(createUser(Role.CUSTOMER, password)).orElseThrow()
        jdbc.update("update users set id = ? where id = ?", SUPPORT_USER_ID, support.id)
        `when`(refreshStore.decideRotation(anyString(), anyString(), anyLong()))
            .thenReturn(RefreshTokenStore.RotationVerdict.Rotate(60_000))

        mockMvc.perform(post("/admin/api/session/login").param("identifier", customer.username).param("password", password))
            .andExpect(status().isUnauthorized)
        mockMvc.perform(post("/api/auth/login").param("identifier", support.username).param("password", password))
            .andExpect(status().isUnauthorized)

        val customerLogin = mockMvc.perform(
            post("/api/auth/login").param("identifier", customer.username).param("password", password),
        ).andExpect(status().isOk)
            .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/api/auth")))
            .andReturn().response
        val customerRefresh = requireNotNull(customerLogin.getCookie("refresh_token")).value
        mockMvc.perform(post("/admin/api/session/refresh").cookie(Cookie("admin_refresh_token", customerRefresh)))
            .andExpect(status().isUnauthorized)
        mockMvc.perform(post("/api/auth/refresh").cookie(Cookie("refresh_token", customerRefresh)))
            .andExpect(status().isOk)

        for ((user, role) in listOf(admin to "ADMIN", support to "SUPPORT")) {
            val response = mockMvc.perform(
                post("/admin/api/session/login").param("identifier", user.username).param("password", password),
            ).andExpect(status().isOk)
                .andExpect(jsonPath("$.data.user_info.role").value(role))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/admin/api/session")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andReturn().response
            val cookie = requireNotNull(response.getCookie("admin_refresh_token"))
            val access = mapper.readTree(response.contentAsString).path("data").path("access_token").stringValue()

            mockMvc.perform(get("/admin/api/session").header(HttpHeaders.AUTHORIZATION, "Bearer $access"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.role").value(role))
            mockMvc.perform(post("/api/auth/refresh").cookie(Cookie("refresh_token", cookie.value)))
                .andExpect(status().isUnauthorized)
            mockMvc.perform(post("/admin/api/session/refresh").cookie(cookie))
                .andExpect(status().isOk)
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("admin_refresh_token=")))
            mockMvc.perform(post("/admin/api/session/logout").cookie(cookie))
                .andExpect(status().isOk)
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("admin_refresh_token=; Path=/admin/api/session")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")))

            if (role == "SUPPORT") {
                for (path in listOf(
                    "/api/support-tickets/options", "/api/support-tickets", "/api/cart", "/admin/api/security-probe",
                    "/admin/api/support-tickets/assignees", "/admin/api/support-tickets/1/internal",
                )) {
                    mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer $access"))
                        .andExpect(status().isForbidden)
                }
                mockMvc.perform(patch("/admin/api/support-tickets/1/assignment").header(HttpHeaders.AUTHORIZATION, "Bearer $access"))
                    .andExpect(status().isForbidden)
                mockMvc.perform(get("/admin/api/support-tickets/9000001").header(HttpHeaders.AUTHORIZATION, "Bearer $access"))
                    .andExpect(status().isNotFound)
            } else {
                mockMvc.perform(get("/admin/api/support-tickets/assignees").header(HttpHeaders.AUTHORIZATION, "Bearer $access"))
                    .andExpect(status().isOk)
            }
        }
    }

    @Test
    fun `administrator reset invalidates the target account access token`() {
        val operator = createUser(Role.ADMIN)
        val target = createUser(Role.ADMIN)
        val operatorAccess = bearerToken(operator, "ADMIN")
        val targetAccess = bearerToken(target, "ADMIN")
        mockMvc.perform(get("/admin/api/session").header(HttpHeaders.AUTHORIZATION, targetAccess))
            .andExpect(status().isOk)
        doAnswer {
            `when`(refreshStore.sessionVersion(target)).thenReturn(UUID.randomUUID())
            1
        }.`when`(refreshStore).revokeAll(target)

        mockMvc.perform(
            put("/admin/api/users/$target/password")
                .header(HttpHeaders.AUTHORIZATION, operatorAccess)
                .param("new_password", "short"),
        ).andExpect(status().isBadRequest)
        verify(refreshStore, never()).revokeAll(target)

        mockMvc.perform(
            put("/admin/api/users/$target/password")
                .header(HttpHeaders.AUTHORIZATION, operatorAccess)
                .param("new_password", "A-new-test-password"),
        ).andExpect(status().isOk)

        mockMvc.perform(get("/admin/api/session").header(HttpHeaders.AUTHORIZATION, targetAccess))
            .andExpect(status().isUnauthorized)
    }

    private fun createUser(role: Role, password: String? = null): Long {
        val username = "security-${UUID.randomUUID()}"
        return requireNotNull(userRepository.saveAndFlush(
            User(username = username, email = "$username@example.test", password = password?.let(passwordEncoder::encode) ?: "test-password", role = role),
        ).id)
    }

    private fun bearerToken(userId: Long, role: String): String =
        "Bearer ${jwtService.issue(userId, TokenType.ACCESS, ttlSeconds = 60, role = role).token}"

    @TestConfiguration(proxyBeanMethods = false)
    @RestController
    class AdminApiSecurityProbe {
        @GetMapping("/admin/api/security-probe")
        fun probe(@AuthenticationPrincipal userId: Long): Map<String, Long> = mapOf("user_id" to userId)
    }
}
