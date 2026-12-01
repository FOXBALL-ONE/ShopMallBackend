package top.foxball.shopmall.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.impl.OutboxRelayScheduler
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxRelaySchedulerTest {
    private val repository = mock(OutboxEventRepository::class.java)
    private val redis = mock(StringRedisTemplate::class.java)
    private val properties = OrderProperties(outboxMaxAttempts = 2)
    private val clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneOffset.UTC)
    private val scheduler = OutboxRelayScheduler(repository, redis, properties, clock)

    @Test
    fun `relay failure persists only a safe code and never logs exception credentials`() {
        val event = relayEvent()
        `when`(redis.opsForStream<String, String>())
            .thenThrow(RedisConnectionFailureException("redis://private-user:private-password@localhost"))
        val logger = LoggerFactory.getLogger(OutboxRelayScheduler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            scheduler.relay()

            assertEquals(OutboxEvent.Status.PENDING, event.status)
            assertEquals(1, event.attempts)
            assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)
            assertEquals("OUTBOX_RELAY_UNAVAILABLE", event.lastErrorCode)
            scheduler.relay()
            assertEquals(OutboxEvent.Status.DEAD, event.status)
            assertEquals(2, event.attempts)
            assertEquals(clock.instant().plusSeconds(4), event.nextAttemptAt)
            assertEquals(2, appender.list.size)
            appender.list.forEach {
                assertNull(it.throwableProxy)
                assertTrue(it.formattedMessage.contains("OUTBOX_RELAY_UNAVAILABLE"))
                assertFalse(it.formattedMessage.contains("private-password"))
                assertFalse(it.formattedMessage.contains("private-user"))
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `timeout has a bounded safe error code`() {
        val event = relayEvent()
        `when`(redis.opsForStream<String, String>()).thenThrow(QueryTimeoutException("sensitive timeout details"))

        scheduler.relay()

        assertEquals("OUTBOX_RELAY_TIMEOUT", event.lastErrorCode)
        assertEquals(1, event.attempts)
    }

    @Test
    fun `successful delivery replaces the old code with its token and retains replay metadata and payload`() {
        val event = relayEvent().apply {
            lastErrorCode = "OUTBOX_RELAY_FAILED"
            lastReplayedBy = 99
            lastReplayedAt = java.time.LocalDateTime.now(clock)
            payload = """{"refundAttemptKey":"original-attempt"}"""
        }
        @Suppress("UNCHECKED_CAST")
        val operations = mock(StreamOperations::class.java) { invocation ->
            if (invocation.method.name == "add") RecordId.of("1-0") else null
        } as StreamOperations<String, String, String>
        `when`(redis.opsForStream<String, String>()).thenReturn(operations)

        scheduler.relay()

        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals(clock.instant(), event.nextAttemptAt)
        assertEquals("OUTBOX_SENT:1-0", event.lastErrorCode)
        assertEquals(99L, event.lastReplayedBy)
        assertEquals(java.time.LocalDateTime.now(clock), event.lastReplayedAt)
        assertEquals("""{"refundAttemptKey":"original-attempt"}""", event.payload)
    }

    @Test
    fun `shipment relay persists the Redis record id as its delivery token`() {
        val event = relayEvent().apply { aggregateType = "SHIPMENT" }
        @Suppress("UNCHECKED_CAST")
        val operations = mock(StreamOperations::class.java) { invocation ->
            if (invocation.method.name == "add") RecordId.of("1732176550000-4") else null
        } as StreamOperations<String, String, String>
        `when`(redis.opsForStream<String, String>()).thenReturn(operations)

        scheduler.relay()

        assertEquals(OutboxEvent.Status.SENT, event.status)
        assertEquals("OUTBOX_SENT:1732176550000-4", event.lastErrorCode)
        assertEquals(clock.instant(), event.nextAttemptAt)
    }

    @Test
    fun `missing redis record id is a failed delivery instead of SENT`() {
        val event = relayEvent()
        @Suppress("UNCHECKED_CAST")
        val operations = mock(StreamOperations::class.java) as StreamOperations<String, String, String>
        `when`(redis.opsForStream<String, String>()).thenReturn(operations)

        scheduler.relay()

        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals(1, event.attempts)
        assertEquals("OUTBOX_RELAY_FAILED", event.lastErrorCode)
    }

    @Test
    fun `expired mail preparations consume their retry budget and remain safe to replay after exhaustion`() {
        val event = relayEvent().apply {
            aggregateType = "ORDER"
            eventType = "PAID"
            status = OutboxEvent.Status.SENT
            lastErrorCode = "OUTBOX_MPRE:1-0"
        }

        scheduler.relay()

        assertEquals(1, event.attempts)
        assertEquals(OutboxEvent.Status.PENDING, event.status)
        assertEquals("OUTBOX_RETRY:1-0:MAIL_PRE", event.lastErrorCode)
        assertEquals(clock.instant().plusSeconds(2), event.nextAttemptAt)
        // 模拟退避后投递，第二个工作者也未在租期内完成准备。
        event.status = OutboxEvent.Status.SENT
        event.lastErrorCode = "OUTBOX_MPRE:2-0"
        scheduler.relay()

        assertEquals(2, event.attempts)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(OutboxMailReview.PREPARATION_ERROR, event.lastErrorCode)
        assertNull(event.nextAttemptAt)
        assertNull(OutboxMailReview.replayBlockReason(event))
        verifyNoInteractions(redis)
    }

    private fun relayEvent(): OutboxEvent = OutboxEvent(id = 7).also {
        `when`(repository.lockRelayBatch(clock.instant(), clock.instant().minusSeconds(properties.outboxAckSlaSeconds)))
            .thenReturn(listOf(it))
    }
}
