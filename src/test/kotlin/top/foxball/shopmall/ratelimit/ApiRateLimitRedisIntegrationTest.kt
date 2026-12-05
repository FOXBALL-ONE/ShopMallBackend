package top.foxball.shopmall.ratelimit

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import top.foxball.shopmall.service.AdminAccessService
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
@Execution(ExecutionMode.SAME_THREAD)
class ApiRateLimitRedisIntegrationTest {
    private lateinit var connectionFactory: LettuceConnectionFactory
    private lateinit var redis: StringRedisTemplate
    private lateinit var service: ApiRateLimitService
    private lateinit var settingsService: RateLimitSettingsService
    private lateinit var filter: ApiRateLimitFilter

    @BeforeEach
    fun setUp() {
        connectionFactory = LettuceConnectionFactory(redisContainer.host, redisContainer.getMappedPort(REDIS_PORT)).apply {
            afterPropertiesSet()
        }
        redis = StringRedisTemplate(connectionFactory).apply { afterPropertiesSet() }
        redis.connectionFactory?.connection?.serverCommands()?.flushDb()
        val properties = RateLimitProperties(identityHashSecret = "a".repeat(32))
        val metrics = RateLimitMetrics(SimpleMeterRegistry())
        service = ApiRateLimitService(
            redis = redis,
            properties = properties,
            metrics = metrics,
        )
        settingsService = RateLimitSettingsService(
            redis = redis,
            properties = properties,
            adminAccessService = org.mockito.Mockito.mock(AdminAccessService::class.java),
            metrics = metrics,
        )
        filter = ApiRateLimitFilter(settingsService, service, ClientIpResolver(properties), JsonMapper(), metrics)
    }

    @Test
    fun `existing Redis settings allow order creation and cashier polling after the browsing limit`() {
        val settingsId = "ac48aacf-61a6-4549-859b-769ca235be53"
        val existingSettings = mapOf(
            "enabled" to "true",
            "authenticated_requests_per_minute" to "10",
            "anonymous_requests_per_minute" to "5",
            "excluded_paths" to "",
            "settings_id" to settingsId,
            "version" to "3",
            "updated_at" to "2026-12-02T15:00:00",
            "updated_by" to "42",
        )
        val settingsHash = redis.opsForHash<String, String>()
        settingsHash.putAll(SETTINGS_KEY, existingSettings)
        val order = "/api/orders/261202150000000001ABCDEFGH"
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken.authenticated(42L, null, emptyList())
        try {
            repeat(9) { assertEquals(200, request("GET", "/api/products").status) }
            assertEquals(200, request("GET", "/api/cart").status)
            assertEquals(429, request("GET", "/api/products").status)
            assertEquals(200, request("POST", "/api/orders/quote").status)
            assertEquals(200, request("POST", "/api/orders/idempotency-keys").status)
            assertEquals(201, request("POST", "/api/orders", successStatus = 201).status)
            assertEquals(200, request("POST", "$order/checkout").status)
            assertEquals(200, request("GET", order).status)
            repeat(15) { assertEquals(200, request("GET", "$order/payment").status) }
            assertEquals(existingSettings, settingsHash.entries(SETTINGS_KEY))

            repeat(5) { assertEquals(200, request("POST", "$order/checkout").status) }
            val cashierBlocked = request("POST", "/api/orders/different-order/checkout")
            assertEquals(429, cashierBlocked.status)
            assertEquals("6", cashierBlocked.getHeader("X-RateLimit-Limit"))
            assertTrue(cashierBlocked.getHeader("Retry-After")!!.toLong() > 0)
            repeat(6) { assertEquals(201, request("POST", "/api/orders", successStatus = 201).status) }
            assertEquals(429, request("POST", "/api/orders/idempotency-keys").status)
            repeat(8) { assertEquals(200, request("GET", "$order/payment").status) }
            assertEquals(429, request("GET", "/api/orders/different-order/payment").status)
            assertEquals(429, request("POST", "$order/cancel").status)
            assertEquals(429, request("GET", "/api/orders").status)

            val command = UpdateRateLimitSettingsCommand(1, 5, listOf("$order/checkout"), 3, settingsId)
            val configured = assertIs<RateLimitSettingsUpdateResult.Updated>(
                settingsService.updateSettings(42, command),
            ).settings
            assertEquals(null, request("POST", "$order/checkout").getHeader("X-RateLimit-Limit"))
            assertEquals(200, request("POST", "$order/checkout").status)
            assertEquals(429, request("POST", "/api/orders/different-order/checkout").status)
            assertEquals("1", request("GET", "/api/products").getHeader("X-RateLimit-Limit"))
            assertIs<RateLimitSettingsUpdateResult.Updated>(
                settingsService.updateEnabled(42, false, configured.version, configured.settingsId),
            )
            assertEquals(200, request("GET", "$order/payment").status)
            assertEquals(null, request("GET", "/api/products").getHeader("X-RateLimit-Limit"))
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun request(method: String, path: String, successStatus: Int = 200): MockHttpServletResponse {
        val response = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest(method, path), response) { _, _ -> response.status = successStatus }
        return response
    }

    @Test
    fun `concurrent requests accept exactly the configured authenticated quota`() {
        val executor = Executors.newFixedThreadPool(24)
        try {
            val decisions = executor.invokeAll(
                (1..80).map {
                    Callable {
                        service.decide(RateLimitIdentityType.AUTHENTICATED, "42", 10)
                    }
                },
            ).map { it.get() }

            assertEquals(10, decisions.count { it.allowed })
            assertEquals(70, decisions.count { !it.allowed })
            assertTrue(decisions.filterNot { it.allowed }.all { it.retryAfterSeconds >= 1 })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `anonymous identities are isolated and HMAC key does not contain raw address`() {
        repeat(5) {
            assertTrue(service.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5).allowed)
        }
        assertFalse(service.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5).allowed)
        assertTrue(service.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.10", 5).allowed)

        val keys = redis.keys("rate-limit:v1:anonymous:*")
        assertTrue(keys.isNotEmpty())
        assertTrue(keys.none { it.contains("198.51.100.9") || it.contains("198.51.100.10") })
    }

    @Test
    fun `switch update creates a complete settings hash from deployment defaults`() {
        val defaults = settingsService.getSettings()
        assertEquals("default", defaults.settingsId)
        assertEquals(0L, defaults.version)
        assertEquals(
            RateLimitSettingsUpdateResult.Conflict(0),
            settingsService.updateEnabled(42, false, defaults.version, "different-generation"),
        )
        val result = settingsService.updateEnabled(
            adminId = 42,
            enabled = false,
            expectedVersion = 0,
            expectedSettingsId = defaults.settingsId,
        )

        val updated = (result as RateLimitSettingsUpdateResult.Updated).settings
        assertFalse(updated.enabled)
        assertEquals(1L, updated.version)
        assertTrue(updated.settingsId != defaults.settingsId)
        assertEquals(RateLimitSettingsSource.REDIS, updated.source)
        assertEquals(10, updated.authenticatedRequestsPerMinute)
        assertEquals(5, updated.anonymousRequestsPerMinute)
        assertEquals(emptyList(), updated.excludedPaths)
        assertEquals("false", redis.opsForHash<String, String>().get("rate-limit:settings:v1", "enabled"))
        assertEquals("10", redis.opsForHash<String, String>().get("rate-limit:settings:v1", "authenticated_requests_per_minute"))
        assertEquals("5", redis.opsForHash<String, String>().get("rate-limit:settings:v1", "anonymous_requests_per_minute"))
    }

    @Test
    fun `atomic settings read distinguishes absent legacy malformed and wrong type keys`() {
        assertEquals(RateLimitSettingsSource.DEFAULT, settingsService.getSettings().source)
        settingsService.updateEnabled(adminId = 42, enabled = false, expectedVersion = 0, expectedSettingsId = "default")
        val settingsHash = redis.opsForHash<String, String>()
        settingsHash.delete(SETTINGS_KEY, "enabled")

        val legacy = settingsService.getSettings()
        assertEquals(RateLimitSettingsSource.REDIS, legacy.source)
        assertTrue(legacy.enabled)
        assertEquals(emptyList(), legacy.excludedPaths)

        settingsHash.delete(SETTINGS_KEY, "excluded_paths")
        assertFailsWith<RateLimitUnavailableException> { settingsService.getSettings() }
        redis.delete(SETTINGS_KEY)
        settingsHash.put(SETTINGS_KEY, "unrecognized_field", "value")
        assertFailsWith<RateLimitUnavailableException> { settingsService.getSettings() }
        redis.opsForValue().set(SETTINGS_KEY, "unexpected string value")
        assertFailsWith<RateLimitUnavailableException> { settingsService.getSettings() }
    }

    @Test
    fun `recovery restores a hash from the wrong Redis type and protects a working strategy`() {
        assertEquals(
            RateLimitSettingsRecoveryResult.Conflict,
            settingsService.recoverSettings(42, true, 12, 6, emptyList(), true),
        )
        redis.opsForValue().set(SETTINGS_KEY, "unreadable configuration")

        assertFailsWith<IllegalArgumentException> {
            settingsService.recoverSettings(42, true, 12, 6, emptyList(), false)
        }
        assertEquals("unreadable configuration", redis.opsForValue().get(SETTINGS_KEY))
        val result = settingsService.recoverSettings(42, true, 12, 6, listOf("/api/catalog/**"), true)
        val restored = assertIs<RateLimitSettingsRecoveryResult.Recovered>(result).settings
        assertEquals(1L, restored.version)
        assertEquals(42L, restored.updatedBy)
        assertEquals(listOf("/api/catalog/**"), restored.excludedPaths)
        assertEquals(restored, settingsService.getSettings())

        assertEquals(
            RateLimitSettingsRecoveryResult.Conflict,
            settingsService.recoverSettings(43, false, 100, 100, emptyList(), true),
        )
        assertEquals(restored, settingsService.getSettings())
    }

    @Test
    fun `concurrent recovery accepts a single replacement and preserves existing request windows`() {
        val initial = assertIs<RateLimitSettingsUpdateResult.Updated>(
            settingsService.updateEnabled(42, true, 0, "default"),
        ).settings
        redis.opsForHash<String, String>().delete(SETTINGS_KEY, "excluded_paths")
        assertTrue(service.decide(RateLimitIdentityType.AUTHENTICATED, "42", 1).allowed)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val results = executor.invokeAll(listOf(42L, 43L).map { adminId ->
                Callable { settingsService.recoverSettings(adminId, true, 1, 5, emptyList(), true) }
            }).map { it.get() }
            val restored = results.filterIsInstance<RateLimitSettingsRecoveryResult.Recovered>().single().settings
            assertEquals(1, results.count { it == RateLimitSettingsRecoveryResult.Conflict })
            assertEquals(initial.version + 1, restored.version)
            assertTrue(initial.settingsId != restored.settingsId)
            assertEquals(restored, settingsService.getSettings())
            assertFalse(service.decide(RateLimitIdentityType.AUTHENTICATED, "42", 1).allowed)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `settings update is versioned and dynamic exclusion matches immediately`() {
        assertEquals(RateLimitSettingsSource.DEFAULT, settingsService.getSettings().source)

        val result = settingsService.updateSettings(
            adminId = 42,
            command = UpdateRateLimitSettingsCommand(
                enabled = false,
                authenticatedRequestsPerMinute = 12,
                anonymousRequestsPerMinute = 6,
                excludedPaths = listOf("/api/files/public", "/api/catalog/**"),
                expectedVersion = 0,
                expectedSettingsId = "default",
            ),
        )
        val updated = (result as RateLimitSettingsUpdateResult.Updated).settings
        assertEquals(1L, updated.version)
        assertFalse(updated.enabled)
        assertEquals("false", redis.opsForHash<String, String>().get("rate-limit:settings:v1", "enabled"))
        assertEquals(listOf("/api/catalog/**", "/api/files/public"), updated.excludedPaths)
        assertEquals(1L, settingsService.getSettings().version)
        assertFalse(settingsService.getSettings().enabled)

        val request = MockHttpServletRequest("GET", "/api/catalog/items")
        assertTrue(settingsService.matchesExcludedPath(updated, request))

        val conflict = settingsService.updateSettings(
            adminId = 42,
            command = UpdateRateLimitSettingsCommand(
                enabled = false,
                authenticatedRequestsPerMinute = 12,
                anonymousRequestsPerMinute = 6,
                excludedPaths = updated.excludedPaths,
                expectedVersion = 0,
                expectedSettingsId = updated.settingsId,
            ),
        )
        assertEquals(RateLimitSettingsUpdateResult.Conflict(1), conflict)

        val toggled = settingsService.updateEnabled(
            adminId = 42,
            enabled = true,
            expectedVersion = 1,
            expectedSettingsId = updated.settingsId,
        )
        val toggledSettings = (toggled as RateLimitSettingsUpdateResult.Updated).settings
        assertEquals(2L, toggledSettings.version)
        assertEquals(updated.settingsId, toggledSettings.settingsId)
        assertTrue(toggledSettings.enabled)
        assertEquals(12, toggledSettings.authenticatedRequestsPerMinute)
        assertEquals(6, toggledSettings.anonymousRequestsPerMinute)
        assertEquals(updated.excludedPaths, toggledSettings.excludedPaths)

        val toggleConflict = settingsService.updateEnabled(
            adminId = 42,
            enabled = false,
            expectedVersion = 1,
            expectedSettingsId = updated.settingsId,
        )
        assertEquals(RateLimitSettingsUpdateResult.Conflict(2), toggleConflict)
    }

    @Test
    fun `recovery that reuses a version blocks stale saves and switches from the old generation`() {
        val command = UpdateRateLimitSettingsCommand(
            authenticatedRequestsPerMinute = 30,
            anonymousRequestsPerMinute = 15,
            excludedPaths = listOf("/api/catalog/**"),
            expectedVersion = 0,
            expectedSettingsId = "default",
        )
        assertEquals(
            RateLimitSettingsUpdateResult.Conflict(0),
            settingsService.updateSettings(42, command.copy(expectedSettingsId = "different-generation")),
        )
        val initial = assertIs<RateLimitSettingsUpdateResult.Updated>(settingsService.updateSettings(42, command)).settings
        val oldForm = command.copy(expectedVersion = initial.version, expectedSettingsId = initial.settingsId)
        redis.opsForHash<String, String>().put(SETTINGS_KEY, "version", "corrupt")
        val recovered = assertIs<RateLimitSettingsRecoveryResult.Recovered>(
            settingsService.recoverSettings(43, true, 18, 9, emptyList(), true),
        ).settings
        assertEquals(1L, recovered.version)
        assertEquals(initial.version, recovered.version)
        assertTrue(initial.settingsId != recovered.settingsId)

        assertEquals(RateLimitSettingsUpdateResult.Conflict(1), settingsService.updateSettings(42, oldForm))
        assertEquals(
            RateLimitSettingsUpdateResult.Conflict(1),
            settingsService.updateEnabled(42, false, initial.version, initial.settingsId),
        )
        assertEquals(recovered, settingsService.getSettings())

        val saved = assertIs<RateLimitSettingsUpdateResult.Updated>(
            settingsService.updateSettings(42, oldForm.copy(expectedSettingsId = recovered.settingsId)),
        ).settings
        assertEquals(2L, saved.version)
        assertEquals(recovered.settingsId, saved.settingsId)
        val switched = assertIs<RateLimitSettingsUpdateResult.Updated>(
            settingsService.updateEnabled(42, false, saved.version, saved.settingsId),
        ).settings
        assertEquals(3L, switched.version)
        assertEquals(recovered.settingsId, switched.settingsId)
        assertFalse(switched.enabled)
        assertEquals(30, switched.authenticatedRequestsPerMinute)
        assertEquals(command.excludedPaths, switched.excludedPaths)
    }

    companion object {
        @Container
        @JvmStatic
        private val redisContainer = GenericContainer("redis:7.4-alpine").withExposedPorts(REDIS_PORT)

        private const val REDIS_PORT = 6379
        private const val SETTINGS_KEY = "rate-limit:settings:v1"
    }
}
