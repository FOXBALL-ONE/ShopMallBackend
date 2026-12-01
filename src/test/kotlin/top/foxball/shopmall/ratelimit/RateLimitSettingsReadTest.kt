package top.foxball.shopmall.ratelimit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.servlet.FilterChain
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.handler.ForbiddenException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RateLimitSettingsReadTest {
    private val redis = mock(StringRedisTemplate::class.java)
    private val properties = RateLimitProperties(identityHashSecret = "a".repeat(32))
    private val registry = SimpleMeterRegistry()
    private val metrics = RateLimitMetrics(registry)
    private val adminAccess = mock(AdminAccessService::class.java)
    private val settingsService = RateLimitSettingsService(
        redis, properties, adminAccess, metrics,
    )

    @Test
    fun `recovery requires current administrator access before reading or writing Redis`() {
        doThrow(ForbiddenException("仅管理员可以执行此操作")).`when`(adminAccess).requireAdmin(42L)

        assertFailsWith<ForbiddenException> {
            settingsService.recoverSettings(42L, true, 10, 5, emptyList(), true)
        }

        verifyNoInteractions(redis)
    }

    private val filter = ApiRateLimitFilter(
        settingsService, ApiRateLimitService(redis, properties, metrics), ClientIpResolver(properties), JsonMapper(), metrics,
    )
    @Test
    fun `requests on both sides of first save use their own complete settings snapshot`() {
        `when`(redis.execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))).thenReturn(listOf("0"), storedSnapshot())
        `when`(redis.execute<String>(any(), anyList(), eq("60000"), eq("5"), any())).thenReturn("1:5:4:0")
        `when`(redis.execute<String>(any(), anyList(), eq("60000"), eq("3"), any())).thenReturn("1:3:2:0")
        val chain = mock(FilterChain::class.java)

        for ((limit, remaining) in listOf("5" to "4", "3" to "2")) {
            val request = MockHttpServletRequest("GET", "/api/products").apply { remoteAddr = "192.0.2.10" }
            val response = MockHttpServletResponse()
            filter.doFilter(request, response, chain)

            assertEquals(200, response.status)
            assertEquals(limit, response.getHeader("X-RateLimit-Limit"))
            assertEquals(remaining, response.getHeader("X-RateLimit-Remaining"))
            assertNull(response.getHeader("Retry-After"))
            verify(chain).doFilter(request, response)
            verify(redis).execute<String>(any(), anyList(), eq("60000"), eq(limit), any())
        }
        verify(redis, times(2)).execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))
        verifyNoMoreInteractions(redis, chain)
    }

    @Test
    fun `nonempty unrecognizable partial or malformed snapshots and a missing Redis response fail closed`() {
        doReturn(
            listOf("1") + List<String?>(8) { null },
            storedSnapshot(excludedPaths = null),
            storedSnapshot(anonymousQuota = "0"),
            listOf("1", "true"),
            null,
        ).`when`(redis).execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))
        val chain = mock(FilterChain::class.java)

        repeat(5) {
            val request = MockHttpServletRequest("GET", "/api/products").apply { remoteAddr = "192.0.2.10" }
            val response = MockHttpServletResponse()
            filter.doFilter(request, response, chain)

            assertEquals(503, response.status)
            assertEquals("1", response.getHeader("Retry-After"))
            assertTrue(response.contentAsString.contains("\"status\":503"))
            assertNull(response.getHeader("X-RateLimit-Limit"))
        }
        verifyNoInteractions(chain)
        verify(redis, times(5)).execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))
        verifyNoMoreInteractions(redis)
    }

    @Test
    fun `stored settings before the runtime switch remain enabled`() {
        `when`(redis.execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))).thenReturn(storedSnapshot(enabled = null))

        val settings = settingsService.getSettings()

        assertTrue(settings.enabled)
        assertEquals(RateLimitSettingsSource.REDIS, settings.source)
        assertEquals(1L, settings.version)
        assertEquals(3, settings.anonymousRequestsPerMinute)
        assertEquals(emptyList(), settings.excludedPaths)
    }

    @Test
    fun `Redis read exceptions propagate as settings unavailable`() {
        val connectionFailure = RedisConnectionFailureException("Redis unavailable")
        `when`(redis.execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))).thenThrow(connectionFailure)

        val failure = assertFailsWith<RateLimitUnavailableException> { settingsService.getSettings() }

        assertEquals(connectionFailure, failure.cause)
        verify(redis).execute<List<*>>(any(), eq(listOf(SETTINGS_KEY)))
        verifyNoMoreInteractions(redis)
    }

    @Test
    fun `corrupt configurations and connection failures have independent incident logs and every 503 is counted`() {
        `when`(redis.execute<List<*>>(any(), eq(listOf(SETTINGS_KEY))))
            .thenReturn(storedSnapshot(anonymousQuota = "0"), listOf("E"), storedSnapshot(excludedPaths = null))
            .thenThrow(RedisConnectionFailureException("Redis unavailable"))
            .thenReturn(storedSnapshot(anonymousQuota = "0"), storedSnapshot(enabled = "false"), listOf("E"))
        val logger = LoggerFactory.getLogger(ApiRateLimitFilter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val chain = mock(FilterChain::class.java)
            for (expected in listOf(503, 503, 503, 503, 503, 200, 503)) {
                val request = MockHttpServletRequest("GET", "/api/products")
                val response = MockHttpServletResponse()
                filter.doFilter(request, response, chain)
                assertEquals(expected, response.status)
                if (expected == 200) verify(chain).doFilter(request, response)
                else assertEquals("1", response.getHeader("Retry-After"))
            }

            assertEquals(6.0, registry.get("shopmall.rate_limit.errors").counter().count())
            assertEquals(
                listOf(
                    Level.ERROR to "Global API rate limiter failed closed because stored rate-limit settings are invalid",
                    Level.ERROR to "Global API rate limiter failed closed because Redis is unavailable during settings read",
                    Level.INFO to "Global API rate limiter Redis settings read recovered",
                    Level.INFO to "Global API rate limiter stored rate-limit settings recovered",
                    Level.ERROR to "Global API rate limiter failed closed because stored rate-limit settings are invalid",
                ),
                appender.list.map { it.level to it.formattedMessage },
            )
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun storedSnapshot(
        enabled: String? = "true",
        anonymousQuota: String = "3",
        excludedPaths: String? = "",
    ): List<String?> = listOf(
        "1",
        enabled,
        "12",
        anonymousQuota,
        excludedPaths,
        UUID(0L, 1L).toString(),
        "1",
        "2026-08-07T11:30:00",
        "42",
    )

    private companion object {
        const val SETTINGS_KEY = "rate-limit:settings:v1"
    }
}
