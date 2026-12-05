package top.foxball.shopmall.service.orderreceipt

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.Mockito.any
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsService.Companion.CHECKSUM_KEY
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsService.Companion.HISTORY_KEY
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Uses the isolated loopback Redis provisioned by the backend verification runner. */
@EnabledIfEnvironmentVariable(named = "SHOPMALL_TEST_REDIS_PORT", matches = "[0-9]+")
class OrderAutoReceiptSettingsRedisIntegrationTest {
    private lateinit var connectionFactory: LettuceConnectionFactory
    private lateinit var redis: StringRedisTemplate
    private lateinit var service: OrderAutoReceiptSettingsService
    private val adminAccess = mock(AdminAccessService::class.java)
    private val keys = listOf(HISTORY_KEY, CHECKSUM_KEY)

    @BeforeEach
    fun setUp() {
        connectionFactory = LettuceConnectionFactory("127.0.0.1", System.getenv("SHOPMALL_TEST_REDIS_PORT").toInt())
        connectionFactory.afterPropertiesSet()
        redis = StringRedisTemplate(connectionFactory)
        connectionFactory.connection.use { assertEquals("PONG", it.ping()) }
        redis.delete(keys)
        service = OrderAutoReceiptSettingsService(redis, adminAccess)
    }

    @AfterEach
    fun tearDown() {
        try {
            if (::redis.isInitialized) redis.delete(keys)
        } finally {
            if (::connectionFactory.isInitialized) connectionFactory.destroy()
        }
    }

    @Test
    fun `scheduler initializes one persistent default and saves retain old UTC policies and audit values`() {
        val beforeInitialization = LocalDateTime.now(ZoneOffset.UTC)
        val defaultPolicy = service.loadPolicies().single()
        val initial = service.getSettings(42)
        assertEquals(defaultPolicy, initial.policy)
        assertEquals(30, defaultPolicy.autoReceiptDays)
        assertTrue(defaultPolicy.effectiveFrom >= beforeInitialization)
        assertEquals(1L, initial.version)
        assertNull(initial.updatedBy)

        val first = service.updateSettings(42, 1, initial.settingsId, initial.version)
        val second = service.updateSettings(Long.MAX_VALUE, 365, first.settingsId, first.version)
        assertEquals(listOf(defaultPolicy, first.policy, second.policy), service.loadPolicies())
        assertTrue(first.policy.effectiveFrom > defaultPolicy.effectiveFrom)
        assertTrue(second.policy.effectiveFrom > first.policy.effectiveFrom)
        assertEquals(initial.settingsId, second.settingsId)
        assertEquals(3L, second.version)
        assertEquals(Long.MAX_VALUE, second.updatedBy)

        val auditRows = assertNotNull(redis.opsForValue().get(HISTORY_KEY)).lines().drop(2)
        assertEquals(
            listOf(listOf("1", "30", "42"), listOf("365", "1", Long.MAX_VALUE.toString())),
            auditRows.map { it.split('|').takeLast(3) },
        )
        keys.forEach { assertEquals(-1L, redis.getExpire(it)) }
    }

    @Test
    fun `parallel updates that read the same snapshot append exactly one version`() {
        val barrier = CyclicBarrier(2)
        val concurrentRedis = spy(redis)
        doAnswer { invocation ->
            barrier.await(5, SECONDS)
            invocation.callRealMethod()
        }.`when`(concurrentRedis).execute<String>(
            any(), eq(keys), eq("append"), anyString(), anyString(), anyString(),
        )
        val initial = service.getSettings(42)

        val results = Executors.newFixedThreadPool(2).use { executor ->
            val updates = listOf(42L to 10, 43L to 20).map { (adminId, days) ->
                executor.submit<Result<OrderAutoReceiptSettings>> {
                    val writer = OrderAutoReceiptSettingsService(concurrentRedis, adminAccess)
                    runCatching { writer.updateSettings(adminId, days, initial.settingsId, initial.version) }
                }
            }
            updates.map { it.get(10, SECONDS) }
        }

        val winner = results.single { it.isSuccess }.getOrThrow()
        assertIs<OrderAutoReceiptSettingsConflictException>(results.single { it.isFailure }.exceptionOrNull())
        assertEquals(2L, winner.version)
        assertEquals(listOf(initial.policy, winner.policy), service.loadPolicies())
        assertEquals(winner, service.getSettings(42))
        verify(concurrentRedis, times(2)).execute<String>(
            any(), eq(keys), eq("append"), anyString(), anyString(), anyString(),
        )
    }

    @Test
    fun `truncated history or either missing key fails closed without rewriting remaining data`() {
        val initial = service.getSettings(42)
        val latest = service.updateSettings(42, 1, initial.settingsId, initial.version)
        val history = assertNotNull(redis.opsForValue().get(HISTORY_KEY))
        val checksum = assertNotNull(redis.opsForValue().get(CHECKSUM_KEY))

        for ((storedHistory, storedChecksum) in listOf(
            history.substringBeforeLast('\n') to checksum,
            "" to checksum,
            null to checksum,
            history to null,
        )) {
            redis.delete(keys)
            storedHistory?.let { redis.opsForValue().set(HISTORY_KEY, it) }
            storedChecksum?.let { redis.opsForValue().set(CHECKSUM_KEY, it) }
            assertFailsWith<OrderAutoReceiptSettingsUnavailableException> { service.loadPolicies() }
            assertFailsWith<OrderAutoReceiptSettingsUnavailableException> {
                service.updateSettings(42, 365, latest.settingsId, latest.version)
            }
            assertEquals(storedHistory, redis.opsForValue().get(HISTORY_KEY))
            assertEquals(storedChecksum, redis.opsForValue().get(CHECKSUM_KEY))
        }
    }

    @Test
    fun `full wipe permits a new activation on a successful read and rejects old forms`() {
        val initial = service.getSettings(42)
        val old = service.updateSettings(42, 15, initial.settingsId, initial.version)
        redis.delete(keys)

        assertFailsWith<OrderAutoReceiptSettingsConflictException> {
            service.updateSettings(42, 50, old.settingsId, old.version)
        }
        keys.forEach { assertEquals(false, redis.hasKey(it)) }

        val reset = service.getSettings(42)
        assertNotEquals(initial.settingsId, reset.settingsId)
        assertTrue(reset.policy.effectiveFrom > old.policy.effectiveFrom)
        assertEquals(30, reset.policy.autoReceiptDays)
        assertEquals(1L, reset.version)
        assertEquals(listOf(reset.policy), service.loadPolicies())
        assertFailsWith<OrderAutoReceiptSettingsConflictException> {
            service.updateSettings(42, 50, initial.settingsId, reset.version)
        }
    }

    @Test
    fun `a wrong Redis type or expiring settings fails closed`() {
        redis.opsForList().rightPush(HISTORY_KEY, "wrong type")
        assertFailsWith<OrderAutoReceiptSettingsUnavailableException> { service.loadPolicies() }
        assertEquals("wrong type", redis.opsForList().index(HISTORY_KEY, 0))
        assertEquals(false, redis.hasKey(CHECKSUM_KEY))

        redis.delete(HISTORY_KEY)
        service.loadPolicies()
        redis.expire(HISTORY_KEY, Duration.ofMinutes(1))
        assertFailsWith<OrderAutoReceiptSettingsUnavailableException> { service.loadPolicies() }
        assertTrue(redis.getExpire(HISTORY_KEY) > 0)
    }
}
