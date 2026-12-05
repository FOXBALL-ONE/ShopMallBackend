package top.foxball.shopmall.ratelimit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.servlet.FilterChain
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiRateLimitFilterTest {
    private val settingsService = mock(RateLimitSettingsService::class.java)
    private val decisionService = mock(ApiRateLimitService::class.java)
    private val clientIpResolver = mock(ClientIpResolver::class.java)
    private val meterRegistry = SimpleMeterRegistry()
    private val metrics = RateLimitMetrics(meterRegistry)
    private val filter = ApiRateLimitFilter(
        settingsService = settingsService,
        rateLimitService = decisionService,
        clientIpResolver = clientIpResolver,
        objectMapper = JsonMapper(),
        metrics = metrics,
    )

    @AfterTest
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `allowed authenticated request continues with quota headers`() {
        val request = request("/api/orders")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(false)
        `when`(
            decisionService.decide(RateLimitIdentityType.AUTHENTICATED, "42", 10),
        ).thenReturn(RateLimitDecision(allowed = true, limit = 10, remaining = 9, retryAfterSeconds = 0))
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken.authenticated(42L, null, emptyList())

        filter.doFilter(request, response, chain)

        assertEquals("10", response.getHeader("X-RateLimit-Limit"))
        assertEquals("9", response.getHeader("X-RateLimit-Remaining"))
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `checkout after a full global window uses separate authenticated Redis keys`() {
        stubSettings()
        val redis = mock(StringRedisTemplate::class.java)
        val service = ApiRateLimitService(redis, RateLimitProperties(identityHashSecret = "a".repeat(32)), metrics)
        val transactionFilter = ApiRateLimitFilter(settingsService, service, clientIpResolver, JsonMapper(), metrics)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken.authenticated(42L, null, emptyList())
        val global = "rate-limit:v1:user:{42}"
        fun stubBucket(key: String, limit: String, first: String, vararg rest: String) {
            `when`(redis.execute<String>(any(), eq(listOf(key)), eq("60000"), eq(limit), any()))
                .thenReturn(first, *rest)
        }
        stubBucket(global, "10", "1:10:9:0", *(8 downTo 0).map { "1:10:$it:0" }.toTypedArray(), "0:10:0:35")
        stubBucket("$global:checkout:quote", "20", "1:20:19:0")
        stubBucket("$global:checkout:order-write", "8", "1:8:7:0", "1:8:6:0")
        stubBucket("$global:checkout:cashier", "6", "1:6:5:0", "0:6:0:40")
        stubBucket("$global:checkout:payment-read", "24", "1:24:23:0", "1:24:22:0", "1:24:21:0")

        fun send(method: String, path: String, successStatus: Int = 200): MockHttpServletResponse {
            val response = MockHttpServletResponse()
            transactionFilter.doFilter(MockHttpServletRequest(method, path), response) { _, _ ->
                response.status = successStatus
            }
            return response
        }

        repeat(9) { assertEquals(200, send("GET", "/api/products").status) }
        assertEquals("0", send("GET", "/api/cart").getHeader("X-RateLimit-Remaining"))
        assertEquals(429, send("GET", "/api/products").status)
        assertEquals("20", send("POST", "/api/orders/quote").getHeader("X-RateLimit-Limit"))
        assertEquals("7", send("POST", "/api/orders/idempotency-keys").getHeader("X-RateLimit-Remaining"))
        assertEquals(201, send("POST", "/api/orders", successStatus = 201).status)
        val order = "/api/orders/order-1"
        assertEquals("5", send("POST", "$order/checkout").getHeader("X-RateLimit-Remaining"))
        assertEquals("23", send("GET", order).getHeader("X-RateLimit-Remaining"))
        assertEquals("22", send("GET", "$order/payment").getHeader("X-RateLimit-Remaining"))
        assertEquals("21", send("GET", "$order/payment").getHeader("X-RateLimit-Remaining"))
        val blocked = send("POST", "/api/orders/order-2/checkout")
        assertEquals(429, blocked.status)
        assertEquals("40", blocked.getHeader("Retry-After"))
        assertEquals(429, send("POST", "$order/cancel").status)
    }

    @Test
    fun `explicit exclusion and disabled settings take precedence on checkout routes`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken.authenticated(42L, null, emptyList())
        val path = "/api/orders/order-1/checkout"
        val request = MockHttpServletRequest("POST", path)
        val excludedResponse = MockHttpServletResponse()
        val disabledResponse = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings(excludedPaths = listOf(path))
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(true)
        filter.doFilter(request, excludedResponse, chain)
        `when`(settingsService.getSettings()).thenReturn(settings.copy(enabled = false, excludedPaths = emptyList(), excludedPathsRaw = ""))
        filter.doFilter(request, disabledResponse, chain)

        verify(chain).doFilter(request, excludedResponse)
        verify(chain).doFilter(request, disabledResponse)
        assertEquals(null, excludedResponse.getHeader("X-RateLimit-Limit"))
        assertEquals(null, disabledResponse.getHeader("X-RateLimit-Limit"))
        verifyNoInteractions(decisionService)
    }

    @Test
    fun `rejected anonymous request writes unified 429 response`() {
        val request = request("/api/products")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(false)
        `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
        `when`(
            decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5),
        ).thenReturn(RateLimitDecision(allowed = false, limit = 5, remaining = 0, retryAfterSeconds = 37))

        filter.doFilter(request, response, chain)

        assertEquals(429, response.status)
        assertEquals("37", response.getHeader("Retry-After"))
        assertEquals("5", response.getHeader("X-RateLimit-Limit"))
        assertEquals("0", response.getHeader("X-RateLimit-Remaining"))
        assertTrue(response.contentAsString.contains("\"status\":429"))
        verifyNoInteractions(chain)
    }

    @Test
    fun `dynamic exclusion skips ip resolution and Redis bucket decision`() {
        val request = request("/api/catalog/public")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings(excludedPaths = listOf("/api/catalog/**"))
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(true)

        filter.doFilter(request, response, chain)

        verify(chain).doFilter(request, response)
        verifyNoInteractions(decisionService, clientIpResolver)
        assertEquals(null, response.getHeader("X-RateLimit-Limit"))
    }

    @Test
    fun `settings failure closes request with unified 503 response`() {
        val request = request("/api/products")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        `when`(settingsService.getSettings()).thenThrow(RateLimitUnavailableException("Redis down"))

        filter.doFilter(request, response, chain)

        assertEquals(503, response.status)
        assertEquals("1", response.getHeader("Retry-After"))
        assertTrue(response.contentAsString.contains("\"status\":503"))
        verifyNoInteractions(chain)
    }

    @Test
    fun `concurrent bucket outages log once and count every unavailable request`() = captureFilterLogs { logs ->
        stubSettings()
        `when`(decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5))
            .thenThrow(RateLimitUnavailableException("Decision failed", QueryTimeoutException("Redis timed out")))
        val chain = mock(FilterChain::class.java)
        val requestCount = 12
        val requests = List(requestCount) {
            request("/api/products").also {
                `when`(clientIpResolver.resolve(it)).thenReturn("198.51.100.9")
            }
        }
        val start = CyclicBarrier(requestCount)
        val executor = Executors.newFixedThreadPool(requestCount)

        val responses = try {
            executor.invokeAll(requests.map { request ->
                Callable {
                    val response = MockHttpServletResponse()
                    start.await(10, TimeUnit.SECONDS)
                    filter.doFilter(request, response, chain)
                    response
                }
            }).map { it.get() }
        } finally {
            executor.shutdownNow()
        }

        responses.forEach {
            assertEquals(503, it.status)
            assertEquals("1", it.getHeader("Retry-After"))
            assertTrue(it.contentAsString.contains("\"status\":503"))
        }
        assertEquals(requestCount.toDouble(), meterRegistry.get("shopmall.rate_limit.errors").counter().count())
        val error = logs.single()
        assertEquals(Level.ERROR, error.level)
        assertTrue(error.formattedMessage.endsWith("bucket decision"))
        assertEquals(null, error.throwableProxy)
        verifyNoInteractions(chain)
    }

    @Test
    fun `settings and bucket recovery are logged after their own successful operation`() = captureFilterLogs { logs ->
        val settings = stubSettings()
        val settingsFailure = RateLimitUnavailableException(
            "Settings unavailable",
            RedisConnectionFailureException("Redis connection failed"),
        )
        `when`(settingsService.getSettings())
            .thenThrow(settingsFailure, settingsFailure)
            .thenReturn(settings, settings, settings)
            .thenThrow(settingsFailure)
        val request = request("/api/products")
        `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
        `when`(decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5))
            .thenThrow(
                RateLimitUnavailableException("Decision failed", QueryTimeoutException("Redis timed out")),
                RateLimitUnavailableException("Decision failed", QueryTimeoutException("Redis timed out")),
            )
            .thenReturn(RateLimitDecision(true, 5, 4, 0))
        val chain = mock(FilterChain::class.java)

        listOf(503, 503, 503, 503, 200, 503).forEach { expectedStatus ->
            val response = MockHttpServletResponse()
            filter.doFilter(request, response, chain)
            assertEquals(expectedStatus, response.status)
            if (expectedStatus == 200) verify(chain).doFilter(request, response)
        }

        assertEquals(5.0, meterRegistry.get("shopmall.rate_limit.errors").counter().count())
        assertEquals(
            listOf(
                Level.ERROR to "Global API rate limiter failed closed because Redis is unavailable during settings read",
                Level.INFO to "Global API rate limiter Redis settings read recovered",
                Level.ERROR to "Global API rate limiter failed closed because Redis is unavailable during bucket decision",
                Level.INFO to "Global API rate limiter Redis bucket decision recovered",
                Level.ERROR to "Global API rate limiter failed closed because Redis is unavailable during settings read",
            ),
            logs.map { it.level to it.formattedMessage },
        )
    }

    @Test
    fun `invalid bucket results are aggregated until a successful decision and every 503 is counted`() =
        captureFilterLogs { logs ->
            stubSettings()
            val request = request("/api/products")
            `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
            val invalid = RateLimitUnavailableException("Invalid bucket result")
            `when`(decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5))
                .thenThrow(invalid, invalid)
                .thenReturn(RateLimitDecision(true, 5, 4, 0))
                .thenThrow(invalid)
            val chain = mock(FilterChain::class.java)

            for (expected in listOf(503, 503, 200, 503)) {
                val response = MockHttpServletResponse()
                filter.doFilter(request, response, chain)
                assertEquals(expected, response.status)
                if (expected == 200) verify(chain).doFilter(request, response)
                else assertEquals("1", response.getHeader("Retry-After"))
            }

            assertEquals(3.0, meterRegistry.get("shopmall.rate_limit.errors").counter().count())
            assertEquals(
                listOf(
                    Level.ERROR to "Global API rate limiter failed closed because bucket decision failed",
                    Level.INFO to "Global API rate limiter bucket decision recovered",
                    Level.ERROR to "Global API rate limiter failed closed because bucket decision failed",
                ),
                logs.map { it.level to it.formattedMessage },
            )
        }

    @Test
    fun `only an authenticated administrator PUT to the exact recovery endpoint reaches downstream during a settings failure`() {
        val recovery = "/admin/api/rate-limit-settings/recover"
        `when`(settingsService.getSettings()).thenThrow(InvalidRateLimitSettingsException())
        val chain = mock(FilterChain::class.java)
        for (role in listOf(null, "ROLE_SUPPORT", "ROLE_CUSTOMER", "ROLE_ADMIN")) {
            SecurityContextHolder.getContext().authentication = role?.let {
                UsernamePasswordAuthenticationToken.authenticated(99L, null, listOf(SimpleGrantedAuthority(it)))
            }
            for ((method, path) in listOf("PUT" to recovery, "GET" to recovery, "PUT" to "/admin/api/rate-limit-settings", "GET" to "/api/products")) {
                val request = MockHttpServletRequest(method, path)
                val response = MockHttpServletResponse()
                filter.doFilter(request, response, chain)
                if (role == "ROLE_ADMIN" && method == "PUT" && path == recovery) {
                    assertEquals(200, response.status)
                    verify(chain).doFilter(request, response)
                } else {
                    assertEquals(503, response.status)
                    assertEquals("1", response.getHeader("Retry-After"))
                }
            }
        }
        org.mockito.Mockito.verifyNoMoreInteractions(chain)
    }

    @Test
    fun `disabled settings continue without matching or bucket decision`() {
        val request = request("/api/products")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        stubSettings().also { settings ->
            val disabled = settings.copy(enabled = false)
            `when`(settingsService.getSettings()).thenReturn(disabled)
        }

        filter.doFilter(request, response, chain)

        verify(chain).doFilter(request, response)
        verifyNoInteractions(decisionService, clientIpResolver)
        assertEquals(null, response.getHeader("X-RateLimit-Limit"))
    }

    @Test
    fun `malformed managed path still enters rate limiting`() {
        val request = request("/api;v=1/products")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(false)
        `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
        `when`(
            decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5),
        ).thenReturn(RateLimitDecision(allowed = true, limit = 5, remaining = 4, retryAfterSeconds = 0))

        filter.doFilter(request, response, chain)

        verify(settingsService).getSettings()
        verify(decisionService).decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5)
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `non post root webhook enters rate limiting`() {
        val request = request("/webhook")
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(false)
        `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
        `when`(
            decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5),
        ).thenReturn(RateLimitDecision(allowed = true, limit = 5, remaining = 4, retryAfterSeconds = 0))

        filter.doFilter(request, response, chain)

        verify(settingsService).getSettings()
        verify(decisionService).decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5)
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `options and fixed webhook exclusions do not access settings`() {
        val optionsRequest = MockHttpServletRequest("OPTIONS", "/api/products")
        val rootWebhookRequest = MockHttpServletRequest("POST", "/webhook")
        val webhookRequest = MockHttpServletRequest("POST", "/api/logistics/webhook/carrier")
        val optionsResponse = MockHttpServletResponse()
        val rootWebhookResponse = MockHttpServletResponse()
        val webhookResponse = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)

        filter.doFilter(optionsRequest, optionsResponse, chain)
        filter.doFilter(rootWebhookRequest, rootWebhookResponse, chain)
        filter.doFilter(webhookRequest, webhookResponse, chain)

        verify(chain).doFilter(optionsRequest, optionsResponse)
        verify(chain).doFilter(rootWebhookRequest, rootWebhookResponse)
        verify(chain).doFilter(webhookRequest, webhookResponse)
        verifyNoInteractions(settingsService, decisionService, clientIpResolver)
    }

    @Test
    fun `authenticated admin live and status GETs bypass Redis without excluding other log requests`() {
        val liveRequest = MockHttpServletRequest("GET", "/admin/api/logs/live")
        val statusRequest = MockHttpServletRequest("GET", "/admin/api/logs/status")
        val settingsRequest = MockHttpServletRequest("GET", "/admin/api/logs/settings")
        val liveResponse = MockHttpServletResponse()
        val statusResponse = MockHttpServletResponse()
        val settingsResponse = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(settingsService.matchesExcludedPath(settings, settingsRequest)).thenReturn(false)
        `when`(decisionService.decide(RateLimitIdentityType.AUTHENTICATED, "42", 10))
            .thenReturn(RateLimitDecision(true, 10, 9, 0))
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken.authenticated(
            42L,
            null,
            listOf(SimpleGrantedAuthority("ROLE_ADMIN")),
        )

        filter.doFilter(liveRequest, liveResponse, chain)
        filter.doFilter(statusRequest, statusResponse, chain)
        verifyNoInteractions(settingsService, decisionService, clientIpResolver)
        filter.doFilter(settingsRequest, settingsResponse, chain)

        verify(chain).doFilter(liveRequest, liveResponse)
        verify(chain).doFilter(statusRequest, statusResponse)
        verify(settingsService).getSettings()
        verify(decisionService).decide(RateLimitIdentityType.AUTHENTICATED, "42", 10)
    }

    @Test
    fun `anonymous diagnostics GETs remain globally rate limited`() {
        val response = MockHttpServletResponse()
        val chain = mock(FilterChain::class.java)
        val settings = stubSettings()
        `when`(decisionService.decide(RateLimitIdentityType.ANONYMOUS, "198.51.100.9", 5))
            .thenReturn(RateLimitDecision(true, 5, 4, 0))

        for (path in listOf("/admin/api/logs/live", "/admin/api/logs/status")) {
            val request = request(path)
            `when`(settingsService.matchesExcludedPath(settings, request)).thenReturn(false)
            `when`(clientIpResolver.resolve(request)).thenReturn("198.51.100.9")
            filter.doFilter(request, response, chain)
            verify(chain).doFilter(request, response)
        }
        assertEquals("5", response.getHeader("X-RateLimit-Limit"))
    }

    private fun stubSettings(excludedPaths: List<String> = emptyList()): RateLimitSettings {
        val rawPaths = excludedPaths.joinToString("\n")
        val settings = RateLimitSettings(
            enabled = true,
            windowSeconds = 60,
            authenticatedRequestsPerMinute = 10,
            anonymousRequestsPerMinute = 5,
            excludedPaths = excludedPaths,
            version = 1,
            source = RateLimitSettingsSource.REDIS,
            updatedAt = LocalDateTime.parse("2026-08-07T11:30:00"),
            updatedBy = 42,
            settingsId = "[REDACTED]-[REDACTED]-[REDACTED]-[REDACTED]-[REDACTED]",
            excludedPathsRaw = rawPaths,
        )
        `when`(settingsService.getSettings()).thenReturn(settings)
        return settings
    }

    private fun request(path: String) = MockHttpServletRequest("GET", path).apply {
        remoteAddr = "198.51.100.9"
    }

    private fun captureFilterLogs(test: (List<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger(ApiRateLimitFilter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            test(appender.list)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
