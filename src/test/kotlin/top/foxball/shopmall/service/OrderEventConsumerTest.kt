package top.foxball.shopmall.service

import io.lettuce.core.RedisCommandExecutionException
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.RedisStreamCommands
import org.springframework.data.redis.connection.lettuce.LettuceExceptionConverter
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.service.impl.OrderEventConsumer
import top.foxball.shopmall.service.impl.OutboxClaimFailure
import top.foxball.shopmall.service.impl.OutboxMessageHandler
import top.foxball.shopmall.service.impl.OutboxDeliveryFailure
import top.foxball.shopmall.service.impl.OutboxDeliveryLease
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class OrderEventConsumerTest {
    private val redis = mock(StringRedisTemplate::class.java)
    @Suppress("UNCHECKED_CAST")
    private val operations = mock(StreamOperations::class.java) as StreamOperations<String, String, String>
    private val handler = mock(OutboxMessageHandler::class.java)
    private val consumer = OrderEventConsumer(redis, handler, OrderProperties())
    private val missingGroup = LettuceExceptionConverter().convert(
        RedisCommandExecutionException("NOGROUP No such key or consumer group"),
    )

    @Test
    fun `new consumer group starts before existing stream records`() {
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val operations = mock(StreamOperations::class.java) as StreamOperations<String, String, String>
        val handler = mock(OutboxMessageHandler::class.java)
        val bootstrapId = RecordId.of("2-0")
        `when`(redis.opsForStream<String, String>()).thenReturn(operations)
        `when`(operations.add("order:events", mapOf("bootstrap" to "true"))).thenReturn(bootstrapId)
        val consumer = OrderEventConsumer(redis, handler, OrderProperties())

        consumer.poll()

        val offset = ArgumentCaptor.forClass(ReadOffset::class.java)
        verify(operations).createGroup(
            org.mockito.ArgumentMatchers.eq("order:events"),
            offset.capture(),
            org.mockito.ArgumentMatchers.eq("order-consumer-group"),
        )
        assertEquals("0-0", offset.value.offset)
        verify(operations).delete("order:events", bootstrapId)
    }

    @Test
    fun `existing consumer group resumes stream processing after a wrapped BUSYGROUP error`() {
        val record = streamRecord(mapOf("outboxId" to "44", "aggregateType" to "PAYMENT", "eventType" to "STRIPE_WEBHOOK"))
        val bootstrapId = RecordId.of("4-0")
        `when`(operations.add("order:events", mapOf("bootstrap" to "true"))).thenReturn(bootstrapId)
        `when`(operations.createGroup("order:events", ReadOffset.from("0-0"), "order-consumer-group"))
            .thenThrow(LettuceExceptionConverter().convert(
                RedisCommandExecutionException("BUSYGROUP Consumer Group name already exists"),
            ))

        consumer.poll()

        verify(operations).delete("order:events", bootstrapId)
        verify(handler).handle(44, "PAYMENT", 0, "STRIPE_WEBHOOK", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `unrelated group creation error prevents reads and retries initialization on the next poll`() {
        val record = streamRecord(mapOf("outboxId" to "44"))
        val bootstrapId = RecordId.of("4-0")
        `when`(operations.add("order:events", mapOf("bootstrap" to "true"))).thenReturn(bootstrapId)
        `when`(operations.createGroup("order:events", ReadOffset.from("0-0"), "order-consumer-group"))
            .thenThrow(LettuceExceptionConverter().convert(
                RedisCommandExecutionException("NOPERM Cannot create group for stream BUSYGROUP"),
            ))
            .thenReturn("OK")

        consumer.poll()

        verify(operations).delete("order:events", bootstrapId)
        verifyNoInteractions(handler)

        consumer.poll()

        verify(handler).handle(44, "", 0, "", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `poll recreates a group lost after a wrapped NOGROUP read failure`() {
        val record = streamRecord(mapOf("outboxId" to "44"))
        `when`(readEntries()).thenReturn(emptyList()).thenThrow(missingGroup).thenReturn(listOf(record))

        consumer.poll()
        consumer.poll()
        consumer.poll()

        verify(operations, times(2)).createGroup("order:events", ReadOffset.from("0-0"), "order-consumer-group")
        verify(handler).handle(44, "", 0, "", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `poll recreates a group lost during pending entry reclaim`() {
        val record = streamRecord(mapOf("outboxId" to "44"))
        `when`(readEntries()).thenReturn(emptyList()).thenReturn(listOf(record))
        `when`(operations.pending("order:events", "order-consumer-group", Range.unbounded<String>(), 100, Duration.ofSeconds(60)))
            .thenThrow(missingGroup)

        consumer.poll()
        consumer.reclaimPending()
        consumer.poll()

        verify(operations, times(2)).createGroup("order:events", ReadOffset.from("0-0"), "order-consumer-group")
        verify(handler).handle(44, "", 0, "", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `stream entry with only outbox id is dispatched and acknowledged`() {
        val record = streamRecord(mapOf("outboxId" to "44"))

        consumer.poll()

        verify(handler).handle(44, "", 0, "", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `invalid stream aggregate id cannot bypass database event handling`() {
        val record = streamRecord(
            mapOf("outboxId" to "44", "aggregateId" to "invalid", "aggregateType" to "ORDER", "eventType" to "PAID"),
        )

        consumer.poll()

        verify(handler).handle(44, "ORDER", 0, "PAID", "3-0")
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `consumer stores only exception class and acknowledges a failure scheduled for retry`() {
        val record = streamRecord(mapOf("outboxId" to "44"))
        val lease = OutboxDeliveryLease("3-0")
        doThrow(OutboxDeliveryFailure(lease, IllegalStateException("provider unavailable")))
            .`when`(handler).handle(44, "", 0, "", "3-0")
        `when`(handler.recordFailure(44, "IllegalStateException", lease)).thenReturn(false)

        consumer.poll()

        verify(handler).recordFailure(44, "IllegalStateException", lease)
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
        verify(operations, never()).add(
            ArgumentMatchers.eq("order:events:dead"),
            ArgumentMatchers.anyMap<String, String>(),
            ArgumentMatchers.any(RedisStreamCommands.XAddOptions::class.java),
        )
    }

    @Test
    fun `exhausted failure adds a dead letter without the exception message`() {
        val values = mapOf("outboxId" to "44", "aggregateId" to "0", "aggregateType" to "PAYMENT", "eventType" to "STRIPE_WEBHOOK")
        val record = streamRecord(values)
        val lease = OutboxDeliveryLease("3-0")
        doThrow(OutboxDeliveryFailure(lease, IllegalArgumentException("provider response invalid")))
            .`when`(handler).handle(44, "PAYMENT", 0, "STRIPE_WEBHOOK", "3-0")
        `when`(handler.recordFailure(44, "IllegalArgumentException", lease)).thenReturn(true)

        consumer.poll()

        verify(handler).recordFailure(44, "IllegalArgumentException", lease)
        verify(operations).add(
            ArgumentMatchers.eq("order:events:dead"),
            ArgumentMatchers.eq(values),
            ArgumentMatchers.any(RedisStreamCommands.XAddOptions::class.java),
        )
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `failure recording outage leaves stream entry pending for reclaim`() {
        val record = streamRecord(mapOf("outboxId" to "44"))
        val lease = OutboxDeliveryLease("3-0")
        doThrow(OutboxDeliveryFailure(lease, IllegalStateException("SMTP unavailable")))
            .`when`(handler).handle(44, "", 0, "", "3-0")
        `when`(handler.recordFailure(44, "IllegalStateException", lease))
            .thenThrow(IllegalStateException("database unavailable"))

        consumer.poll()

        verify(operations, never()).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `early shipment delivery is left pending until the relay transaction commits`() {
        val values = mapOf(
            "outboxId" to "44",
            "aggregateType" to "SHIPMENT",
            "aggregateId" to "30",
            "eventType" to "SHIPMENT_LABEL_REQUESTED",
        )
        val record = streamRecord(values)
        `when`(handler.handle(44, "SHIPMENT", 30, "SHIPMENT_LABEL_REQUESTED", "3-0")).thenReturn(false)

        consumer.poll()

        verify(handler).handle(44, "SHIPMENT", 30, "SHIPMENT_LABEL_REQUESTED", "3-0")
        verify(operations, never()).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `shipment processing failure records only its exact lease and acknowledges the failed delivery`() {
        val values = mapOf(
            "outboxId" to "44",
            "aggregateType" to "SHIPMENT",
            "aggregateId" to "30",
            "eventType" to "SHIPMENT_DISPATCHED",
        )
        val record = streamRecord(values)
        val lease = OutboxDeliveryLease("3-0")
        doThrow(OutboxDeliveryFailure(lease, IllegalStateException("SMTP unavailable")))
            .`when`(handler).handle(44, "SHIPMENT", 30, "SHIPMENT_DISPATCHED", "3-0")
        `when`(handler.recordFailure(44, "IllegalStateException", lease)).thenReturn(false)

        consumer.poll()

        verify(handler).recordFailure(44, "IllegalStateException", lease)
        verify(operations).acknowledge("order:events", "order-consumer-group", record.id)
    }

    @Test
    fun `shipment claim failure without a lease leaves the stream record pending`() {
        val values = mapOf("outboxId" to "44", "aggregateType" to "SHIPMENT")
        val record = streamRecord(values)
        doThrow(OutboxClaimFailure(IllegalStateException("database unavailable")))
            .`when`(handler).handle(44, "SHIPMENT", 0, "", "3-0")

        consumer.poll()

        verify(handler, never()).recordFailure(44, "IllegalStateException", null)
        verify(operations, never()).acknowledge("order:events", "order-consumer-group", record.id)
    }

    private fun streamRecord(values: Map<String, String>): MapRecord<String, String, String> {
        val record = MapRecord.create("order:events", values).withId(RecordId.of("3-0"))
        `when`(redis.opsForStream<String, String>()).thenReturn(operations)
        `when`(readEntries()).thenReturn(listOf(record))
        `when`(
            handler.handle(
                values["outboxId"]?.toLongOrNull() ?: 0,
                values["aggregateType"].orEmpty(),
                values["aggregateId"]?.toLongOrNull() ?: 0,
                values["eventType"].orEmpty(),
                record.id.value,
            ),
        ).thenReturn(true)
        return record
    }

    private fun readEntries() = operations.read(
        ArgumentMatchers.any(Consumer::class.java),
        ArgumentMatchers.any(StreamReadOptions::class.java),
        ArgumentMatchers.any<StreamOffset<String>>(),
    )
}
