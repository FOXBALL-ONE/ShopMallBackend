package top.foxball.shopmall.repository

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.test.context.ActiveProfiles
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import java.time.Instant
import kotlin.test.assertEquals

@DataJpaTest
@ActiveProfiles("test")
class OutboxEventRepositoryIntegrationTest @Autowired constructor(
    private val repository: OutboxEventRepository,
    private val entityManager: EntityManager,
) {
    @Test
    fun `cleanup keeps Stripe completion evidence until payment leaves pending`() {
        val processing = order("processing", OrderPaymentStatus.PROCESSING).apply {
            stripeCheckoutSessionId = "cs_$id"
        }
        val pending = order("pending")
        val paid = order("paid", OrderPaymentStatus.PAID, OrderStatus.PAID)
        val deleted = order("deleted", OrderPaymentStatus.CANCELLED, OrderStatus.DELETED)
        val removed = order("removed")
        val processingEvent = completionEvent(requireNotNull(processing.id))
        val pendingEvent = completionEvent(requireNotNull(pending.id))
        completionEvent(requireNotNull(paid.id))
        completionEvent(requireNotNull(deleted.id))
        completionEvent(requireNotNull(removed.id))
        acknowledged("PAYMENT", 0, "STRIPE_WEBHOOK")
        acknowledged("ORDER", requireNotNull(pending.id), "STRIPE_WEBHOOK")
        entityManager.remove(removed)

        assertEquals(5, cleanAcknowledged())
        assertEquals(setOf(processingEvent, pendingEvent), remainingEventIds())

        val settled = entityManager.find(OrderEntity::class.java, processing.id)
        settled.status = OrderStatus.PAID
        settled.paymentStatus = OrderPaymentStatus.PAID
        assertEquals(1, cleanAcknowledged())
        assertEquals(setOf(pendingEvent), remainingEventIds())
    }

    @Test
    fun `cleanup keeps Stripe creation parameters while the unbound session can be created`() {
        val eligible = order("eligible", expiresAt = future)
        val bound = order("bound", expiresAt = future).apply { stripeCheckoutSessionId = "cs_bound" }
        val expired = order("expired")
        val processing = order("processing", OrderPaymentStatus.PROCESSING, expiresAt = future)
        val cancelled = order("cancelled", OrderPaymentStatus.CANCELLED, OrderStatus.CANCELLED, future)
        val alipay = order("alipay", expiresAt = future).apply { paymentProvider = "alipay" }
        val creationParameters = """{"expiresAt":"2099-01-01T00:00:00Z","storefrontBaseUrl":"https://shop.example"}"""
        val eligibleEvent = acknowledged(
            "ORDER", requireNotNull(eligible.id), "STRIPE_CHECKOUT_CREATION", payload = creationParameters,
        )
        for (ineligible in listOf(bound, expired, processing, cancelled, alipay)) {
            acknowledged(
                "ORDER", requireNotNull(ineligible.id), "STRIPE_CHECKOUT_CREATION", payload = creationParameters,
            )
        }
        acknowledged("PAYMENT", requireNotNull(eligible.id), "STRIPE_CHECKOUT_CREATION")

        assertEquals(6, cleanAcknowledged())
        assertEquals(setOf(eligibleEvent), remainingEventIds())

        entityManager.find(OrderEntity::class.java, eligible.id).stripeCheckoutSessionId = "cs_eligible"
        assertEquals(1, cleanAcknowledged())
        assertEquals(emptySet(), remainingEventIds())
    }

    @Test
    fun `cleanup preserves historical exceptions and deletes only acknowledged events older than the cutoff`() {
        val retained = setOf(
            acknowledged("ORDER", 0, "PAYMENT_DISPUTE"),
            acknowledged("ORDER", 0, "PAYMENT_INVENTORY_REVIEW"),
            acknowledged("ORDER", 0, "REFUND_CONFIRMED"),
            acknowledged("ORDER", 0, "REFUND_REQUESTED_NOTICE"),
            acknowledged("ORDER", 0, "ORDER_CREATED", acknowledgedAt = cutoff),
            acknowledged("ORDER", 0, "ORDER_CREATED", acknowledgedAt = cutoff.plusSeconds(1)),
            acknowledged("ORDER", 0, "ORDER_CREATED", acknowledgedAt = null),
            acknowledged("ORDER", 0, "ORDER_CREATED", status = OutboxEvent.Status.NEEDS_REPLAY),
        )
        acknowledged("ORDER", 0, "ORDER_CREATED")

        assertEquals(1, cleanAcknowledged())
        assertEquals(retained, remainingEventIds())
    }

    @Test
    fun `relay batch includes due lease and stale sent but excludes fresh sent`() {
        val now = Instant.parse("2026-11-21T08:09:10Z")
        val sentBefore = now.minusSeconds(60)
        val dueLease = repository.save(
            OutboxEvent(
                aggregateType = "SHIPMENT",
                aggregateId = 11,
                eventType = "SHIPMENT_LABEL_REQUESTED",
                status = OutboxEvent.Status.SENT,
                nextAttemptAt = now.minusSeconds(1),
                lastErrorCode = "OUTBOX_LEASE:172-0",
            ),
        )
        val freshLease = repository.save(
            OutboxEvent(
                aggregateType = "SHIPMENT",
                aggregateId = 12,
                eventType = "SHIPMENT_LABEL_REQUESTED",
                status = OutboxEvent.Status.SENT,
                nextAttemptAt = now.plusSeconds(1),
                lastErrorCode = "OUTBOX_LEASE:173-0",
            ),
        )
        val freshSent = repository.save(
            OutboxEvent(
                aggregateType = "SHIPMENT",
                aggregateId = 13,
                eventType = "SHIPMENT_LABEL_REQUESTED",
                status = OutboxEvent.Status.SENT,
                nextAttemptAt = now.minusSeconds(1),
                lastErrorCode = "OUTBOX_SENT:174-0",
            ),
        )
        val staleSent = repository.save(
            OutboxEvent(
                aggregateType = "SHIPMENT",
                aggregateId = 14,
                eventType = "SHIPMENT_LABEL_REQUESTED",
                status = OutboxEvent.Status.SENT,
                nextAttemptAt = sentBefore.minusSeconds(1),
                lastErrorCode = "OUTBOX_SENT:175-0",
            ),
        )

        entityManager.flush()
        val selected = repository.lockRelayBatch(now, sentBefore)
            .mapNotNull { it.id }
            .toSet()

        assertEquals(setOf(dueLease.id, staleSent.id), selected)
        assertEquals(false, selected.contains(freshLease.id))
        assertEquals(false, selected.contains(freshSent.id))
    }

    private fun order(
        suffix: String,
        paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PENDING_PAYMENT,
        status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        expiresAt: Instant = oldAcknowledgment,
    ): OrderEntity = OrderEntity(
        orderNo = "OUTBOX-$suffix",
        customerId = 1,
        status = status,
        paymentStatus = paymentStatus,
        expiresAt = expiresAt,
        shippingAddress = OrderShippingAddress(
            name = "Recipient",
            phone = "+10000000000",
            country = "US",
            city = "New York",
            address1 = "1 Main Street",
        ),
    ).also(entityManager::persist)

    private fun completionEvent(orderId: Long): Long = acknowledged(
        "PAYMENT", orderId, "STRIPE_WEBHOOK",
        payload = """{"stripeEventId":"evt_$orderId","checkoutSessionId":"cs_$orderId","checkoutCompletedAt":1700000000}""",
    )

    private fun acknowledged(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
        acknowledgedAt: Instant? = oldAcknowledgment,
        status: OutboxEvent.Status = OutboxEvent.Status.ACKNOWLEDGED,
        payload: String = "{}",
    ): Long = requireNotNull(
        repository.save(
            OutboxEvent(
                aggregateType = aggregateType,
                aggregateId = aggregateId,
                eventType = eventType,
                payload = payload,
                status = status,
                acknowledgedAt = acknowledgedAt,
            ),
        ).id,
    )

    private fun cleanAcknowledged(): Int {
        entityManager.flush()
        val deleted = repository.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, cutoff)
        entityManager.clear()
        return deleted
    }

    private fun remainingEventIds(): Set<Long> = repository.findAll().map { requireNotNull(it.id) }.toSet()

    private companion object {
        val cutoff: Instant = Instant.parse("2026-11-01T00:00:00Z")
        val oldAcknowledgment: Instant = cutoff.minusSeconds(1)
        val future: Instant = Instant.parse("2099-01-01T00:00:00Z")
    }
}
