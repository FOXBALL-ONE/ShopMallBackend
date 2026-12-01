package top.foxball.shopmall.service

import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.ShipmentIdentity
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.impl.PaymentInventoryService
import top.foxball.shopmall.service.impl.ShipmentRecoveryServiceImpl
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ShipmentRecoveryServiceImplTest {
    private val shipmentRepository = mock(ShipmentRepository::class.java)
    private val orderRepository = mock(OrderRepository::class.java)
    private val outboxRepository = mock(OutboxEventRepository::class.java)
    private val auditRepository = mock(PaymentTaskReplayAuditRepository::class.java)
    private val stripeWebhookEventRepository = mock(StripeWebhookEventRepository::class.java)
    private val adminAccessService = mock(AdminAccessService::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-11-21T08:09:10Z"), ZoneId.of("Asia/Shanghai"))
    private val service = ShipmentRecoveryServiceImpl(
        shipmentRepository,
        orderRepository,
        outboxRepository,
        auditRepository,
        stripeWebhookEventRepository,
        adminAccessService,
        clock,
    )

    @Test
    fun `get exposes failed task and hides sent lease marker`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        val event = task("SHIPMENT_LABEL_REQUESTED", OutboxEvent.Status.SENT).apply {
            lastErrorCode = "OUTBOX_LEASE:172-0"
        }
        `when`(shipmentRepository.findByShipmentNo("S-1")).thenReturn(shipment)
        `when`(orderRepository.findById(42)).thenReturn(Optional.of(order()))
        `when`(
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "SHIPMENT", 7, "SHIPMENT_LABEL_REQUESTED",
            ),
        ).thenReturn(event)

        val result = service.get(99, "S-1")

        assertEquals(false, result.retryable)
        assertEquals(OutboxEvent.Status.SENT, result.taskStatus)
        assertNull(result.lastErrorCode)
        assertEquals("SHIPMENT_LABEL_REQUESTED", result.taskType)
        verify(adminAccessService).requireAdmin(99)
    }

    @Test
    fun `get publishes retry suffix while preserving terminal error codes`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        val event = task("SHIPMENT_LABEL_REQUESTED", OutboxEvent.Status.PENDING).apply {
            lastErrorCode = "OUTBOX_RETRY:172-0:CarrierException"
        }
        `when`(shipmentRepository.findByShipmentNo("S-1")).thenReturn(shipment)
        `when`(orderRepository.findById(42)).thenReturn(Optional.of(order()))
        `when`(
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "SHIPMENT", 7, "SHIPMENT_LABEL_REQUESTED",
            ),
        ).thenReturn(event)

        assertEquals("CarrierException", service.get(99, "S-1").lastErrorCode)

        event.lastErrorCode = "CarrierException"
        assertEquals("CarrierException", service.get(99, "S-1").lastErrorCode)
    }

    @Test
    fun `shipment recovery cannot bypass manual mail review`() {
        val shipment = shipment(ShipmentStatus.IN_TRANSIT)
        val event = task("SHIPMENT_DISPATCHED", OutboxEvent.Status.NEEDS_REPLAY).apply {
            lastErrorCode = "OUTBOX_MAYBE:172-0"
        }
        stubLockedShipment(shipment, event)
        `when`(shipmentRepository.findByShipmentNo("S-1")).thenReturn(shipment)
        `when`(orderRepository.findById(42)).thenReturn(Optional.of(order()))
        `when`(outboxRepository.findShipmentMailReviewTaskIds(7, PaymentTaskScope.failedStatuses))
            .thenReturn(listOf(9, 8))

        val result = service.get(99, "S-1")
        assertEquals(false, result.retryable)
        assertEquals(OutboxMailReview.UNCERTAIN_ERROR, result.lastErrorCode)
        assertEquals(listOf(9L, 8L), result.mailReviewTaskIds)
        assertFailsWith<ShipmentStatusException> { service.retry(99, "S-1", "请求重试") }
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        verifyNoInteractions(auditRepository)
    }

    @Test
    fun `ordinary shipment mail recovery rejects reserved audit markers before changing the task`() {
        val event = task("SHIPMENT_DISPATCHED", OutboxEvent.Status.NEEDS_REPLAY).apply {
            lastErrorCode = OutboxMailReview.PREPARATION_ERROR
        }
        stubLockedShipment(shipment(ShipmentStatus.IN_TRANSIT), event)

        assertFailsWith<IllegalArgumentException> {
            service.retry(99, "S-1", "[DELIVERY_CONFIRMED] 已修复模板")
        }

        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, event.status)
        assertEquals(OutboxMailReview.PREPARATION_ERROR, event.lastErrorCode)
        assertNull(event.lastReplayedBy)
        verifyNoInteractions(auditRepository)
    }

    @Test
    fun `retry resets failed label task in place and appends an audit record`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        val event = task("SHIPMENT_LABEL_REQUESTED", OutboxEvent.Status.NEEDS_REPLAY).apply {
            attempts = 8
            payload = "{\"shipmentId\":7}"
            lastErrorCode = "CarrierException"
        }
        stubLockedShipment(shipment, event)

        val result = service.retry(99, "S-1", "  已核对承运商状态  ")

        assertEquals(false, result.retryable)
        assertEquals(OutboxEvent.Status.PENDING, result.taskStatus)
        assertEquals("SHIPMENT_LABEL_REQUESTED", result.taskType)
        assertEquals(0, event.attempts)
        assertEquals(clock.instant(), event.nextAttemptAt)
        assertNull(event.lastErrorCode)
        assertEquals("{\"shipmentId\":7}", event.payload)
        assertEquals(LocalDateTime.of(2026, 11, 21, 16, 9, 10), event.lastReplayedAt)
        assertEquals(99L, event.lastReplayedBy)

        val audit = ArgumentCaptor.forClass(PaymentTaskReplayAudit::class.java)
        verify(auditRepository).save(audit.capture())
        assertEquals(8, audit.value.previousAttempts)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, audit.value.previousStatus)
        assertEquals("已核对承运商状态", audit.value.reason)
        assertEquals(99L, audit.value.operatorId)
        verify(outboxRepository).lockById(8)
    }

    @Test
    fun `retry accepts system cancellation without a tracking number and selects cancel task`() {
        val shipment = shipment(ShipmentStatus.CANCEL_PENDING).apply {
            cancelReason = PaymentInventoryService.REFUND_CANCEL_REASON
        }
        val event = task("SHIPMENT_CANCEL_REQUESTED", OutboxEvent.Status.DEAD)
        stubLockedShipment(shipment, event)

        val result = service.retry(99, "S-1", "确认退款已完成")

        assertEquals("SHIPMENT_CANCEL_REQUESTED", result.taskType)
        assertEquals(OutboxEvent.Status.PENDING, result.taskStatus)
        assertNull(result.lastErrorCode)
    }

    @Test
    fun `retry rejects cancelled shipments before looking up a task`() {
        val shipment = shipment(ShipmentStatus.CANCELLED)
        val identity = identity()
        `when`(shipmentRepository.findIdentityByShipmentNo("S-1")).thenReturn(identity)
        `when`(orderRepository.lockById(42)).thenReturn(order())
        `when`(shipmentRepository.findByIdForUpdate(7)).thenReturn(shipment)

        assertFailsWith<ShipmentStatusException> { service.retry(99, "S-1", "错误任务") }

        verifyNoInteractions(outboxRepository, auditRepository)
    }

    @Test
    fun `retry rejects label recovery while order funding is on hold`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        val event = task("SHIPMENT_LABEL_REQUESTED", OutboxEvent.Status.DEAD)
        `when`(shipmentRepository.findIdentityByShipmentNo("S-1")).thenReturn(identity())
        `when`(orderRepository.lockById(42)).thenReturn(order().apply { paymentStatus = OrderPaymentStatus.REFUNDING })
        `when`(shipmentRepository.findByIdForUpdate(7)).thenReturn(shipment)

        assertFailsWith<ShipmentStatusException> { service.retry(99, "S-1", "恢复") }

        verifyNoInteractions(auditRepository)
        verifyNoInteractions(outboxRepository)
        assertEquals(OutboxEvent.Status.DEAD, event.status)
    }

    private fun stubLockedShipment(shipment: Shipment, event: OutboxEvent) {
        `when`(shipmentRepository.findIdentityByShipmentNo("S-1")).thenReturn(identity())
        `when`(orderRepository.lockById(42)).thenReturn(order())
        `when`(shipmentRepository.findByIdForUpdate(7)).thenReturn(shipment)
        `when`(
            outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "SHIPMENT", 7, event.eventType,
            ),
        ).thenReturn(event)
        `when`(outboxRepository.lockById(8)).thenReturn(event)
    }

    private fun identity() = object : ShipmentIdentity {
        override val shipmentId = 7L
        override val orderId = 42L
    }

    private fun shipment(status: ShipmentStatus) = Shipment(
        id = 7,
        shipmentNo = "S-1",
        orderId = 42,
        carrierCode = CarrierCode.MANUAL,
        status = status,
        createdBy = 1,
    )

    private fun order() = OrderEntity(
        id = 42,
        orderNo = "O-1",
        customerId = 5,
        status = OrderStatus.PAID,
        paymentStatus = OrderPaymentStatus.PAID,
    )

    private fun task(type: String, status: OutboxEvent.Status) = OutboxEvent(
        id = 8,
        aggregateType = "SHIPMENT",
        aggregateId = 7,
        eventType = type,
        payload = "{\"shipmentId\":7}",
        status = status,
        attempts = 4,
    )
}
