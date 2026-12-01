package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StreamOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.impl.OutboxClaimFailure
import top.foxball.shopmall.service.impl.OutboxMessageHandler
import top.foxball.shopmall.service.impl.OutboxRelayScheduler
import top.foxball.shopmall.service.impl.ShipmentDispatchNotification
import top.foxball.shopmall.service.impl.ShipmentOutboxProcessor
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OutboxEmailDeliveryIntegrationTest @Autowired constructor(
    private val repository: OutboxEventRepository,
    private val orderRepository: OrderRepository,
    private val transactionManager: PlatformTransactionManager,
) {
    @Test
    fun `relay skips a slow email across lease expiration and reclaims an abandoned email`() {
        val now = Instant.parse("2026-11-29T00:00:00Z")
        val properties = OrderProperties(outboxAckSlaSeconds = 1)
        val shipmentMail = mock(ShipmentDispatchNotification::class.java)
        val handler = OutboxMessageHandler(
            repository, orderRepository, mock(OrderPaymentService::class.java), mock(OrderMailService::class.java),
            mock(ShipmentOutboxProcessor::class.java), shipmentMail, mock(StripeService::class.java),
            properties, Clock.fixed(now, ZoneOffset.UTC), transactionManager,
        )
        val sending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val activeId = requireNotNull(repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = 42, eventType = "SHIPMENT_DISPATCHED",
                status = OutboxEvent.Status.SENT, nextAttemptAt = now, lastErrorCode = "OUTBOX_SENT:10-0",
            ),
        ).id)
        val abandonedId = requireNotNull(repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = 43, eventType = "SHIPMENT_DISPATCHED",
                status = OutboxEvent.Status.SENT, nextAttemptAt = now.plusSeconds(1), lastErrorCode = "OUTBOX_MPRE:11-0",
            ),
        ).id)
        val transactions = TransactionTemplate(transactionManager)
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val stream = mock(StreamOperations::class.java) { invocation ->
            if (invocation.method.name == "add") RecordId.of("11-1") else null
        } as StreamOperations<String, String, String>
        `when`(redis.opsForStream<String, String>()).thenReturn(stream)
        val executor = Executors.newSingleThreadExecutor()
        `when`(shipmentMail.prepare(42, "$activeId/10-0")).thenReturn({
            sending.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS), "Timed out waiting to finish the simulated email")
        })
        `when`(shipmentMail.prepare(43, "$abandonedId/11-1")).thenReturn({})
        try {
            val delivery = executor.submit<Boolean> {
                handler.handle(activeId, "SHIPMENT", 42, "SHIPMENT_DISPATCHED", "10-0")
            }
            assertTrue(sending.await(10, TimeUnit.SECONDS), "Simulated email did not start")
            val later = now.plusSeconds(2)
            val recovery = OutboxRelayScheduler(repository, redis, properties, Clock.fixed(later, ZoneOffset.UTC))
            repeat(2) { transactions.executeWithoutResult { recovery.relay() } }
            verifyNoInteractions(redis)
            val retry = repository.findById(abandonedId).orElseThrow()
            assertEquals(OutboxEvent.Status.PENDING, retry.status)
            assertEquals(1, retry.attempts)
            assertEquals(later.plusSeconds(2), retry.nextAttemptAt)
            assertEquals("OUTBOX_RETRY:11-0:MAIL_PRE", retry.lastErrorCode)
            assertTrue(handler.handle(abandonedId, "SHIPMENT", 43, "SHIPMENT_DISPATCHED", "11-0"))
            val redelivery = OutboxRelayScheduler(repository, redis, properties, Clock.fixed(later.plusSeconds(2), ZoneOffset.UTC))
            transactions.executeWithoutResult { redelivery.relay() }
            assertEquals("OUTBOX_SENT:11-1", repository.findById(abandonedId).orElseThrow().lastErrorCode)
            assertTrue(handler.handle(abandonedId, "SHIPMENT", 43, "SHIPMENT_DISPATCHED", "11-1"))
            release.countDown()
            assertTrue(delivery.get(10, TimeUnit.SECONDS))
            assertTrue(handler.handle(activeId, "SHIPMENT", 42, "SHIPMENT_DISPATCHED", "10-0"))
            verify(shipmentMail).prepare(42, "$activeId/10-0")
            verify(shipmentMail).prepare(43, "$abandonedId/11-1")
            assertEquals(OutboxEvent.Status.ACKNOWLEDGED, repository.findById(activeId).orElseThrow().status)
            assertEquals(OutboxEvent.Status.ACKNOWLEDGED, repository.findById(abandonedId).orElseThrow().status)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `successful SMTP followed by a rolled back acknowledgement parks the committed attempt`() {
        val now = Instant.parse("2026-11-29T00:00:00Z")
        val properties = OrderProperties(outboxAckSlaSeconds = 1)
        val shipmentMail = mock(ShipmentDispatchNotification::class.java)
        var commits = 0
        val failAcknowledgement = object : PlatformTransactionManager by transactionManager {
            override fun commit(status: TransactionStatus) {
                if (++commits == 3) {
                    transactionManager.rollback(status)
                    error("Simulated database failure before acknowledgement commit")
                }
                transactionManager.commit(status)
            }
        }
        val handler = OutboxMessageHandler(
            repository, orderRepository, mock(OrderPaymentService::class.java), mock(OrderMailService::class.java),
            mock(ShipmentOutboxProcessor::class.java), shipmentMail, mock(StripeService::class.java),
            properties, Clock.fixed(now, ZoneOffset.UTC), failAcknowledgement,
        )
        val event = repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = 52, eventType = "SHIPMENT_DISPATCHED",
                status = OutboxEvent.Status.SENT, nextAttemptAt = now, lastErrorCode = "OUTBOX_SENT:20-0",
            ),
        )
        val id = requireNotNull(event.id)
        var smtpAccepted = 0
        `when`(shipmentMail.prepare(52, "$id/20-0")).thenReturn({ smtpAccepted += 1 })

        assertFailsWith<OutboxClaimFailure> {
            handler.handle(id, "SHIPMENT", 52, "SHIPMENT_DISPATCHED", "20-0")
        }
        assertEquals(1, smtpAccepted)
        val afterCrash = repository.findById(id).orElseThrow()
        assertEquals(OutboxEvent.Status.SENT, afterCrash.status)
        assertEquals("OUTBOX_MAIL:20-0", afterCrash.lastErrorCode)
        assertFalse(handler.handle(id, "SHIPMENT", 52, "SHIPMENT_DISPATCHED", "20-0"))

        val legacy = repository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = 53, eventType = "SHIPMENT_DISPATCHED",
                status = OutboxEvent.Status.SENT, nextAttemptAt = now, lastErrorCode = "OUTBOX_LEASE:21-0",
            ),
        )
        val redis = mock(StringRedisTemplate::class.java)
        val relay = OutboxRelayScheduler(repository, redis, properties, Clock.fixed(now.plusSeconds(2), ZoneOffset.UTC))
        val transactions = TransactionTemplate(transactionManager)
        repeat(2) { transactions.executeWithoutResult { relay.relay() } }
        verifyNoInteractions(redis)
        val parked = repository.findById(id).orElseThrow()
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, parked.status)
        assertEquals(0, parked.attempts)
        assertEquals("OUTBOX_MAYBE:20-0", parked.lastErrorCode)
        assertEquals(null, parked.nextAttemptAt)
        val legacyParked = repository.findById(requireNotNull(legacy.id)).orElseThrow()
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, legacyParked.status)
        assertEquals(OutboxMailReview.UNCERTAIN_ERROR, legacyParked.lastErrorCode)
        assertTrue(handler.handle(id, "SHIPMENT", 52, "SHIPMENT_DISPATCHED", "20-0"))
        assertEquals(1, smtpAccepted)
    }
}
