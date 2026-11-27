package top.foxball.shopmall.service

import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.handler.CarrierException
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.logistics.CancelLabelRequest
import top.foxball.shopmall.logistics.CancelLabelResult
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierCapabilities
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.logistics.LabelRequest
import top.foxball.shopmall.logistics.LabelResponse
import top.foxball.shopmall.logistics.TrackingEvent
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ShipmentIdentity
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.impl.ShipmentOutboxProcessor
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ShipmentOutboxProcessorTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val shipmentRepository = mock(ShipmentRepository::class.java)
    private val shipmentItemRepository = mock(ShipmentItemRepository::class.java)
    private val eventPublisher = mock(DomainEventPublisher::class.java)
    private val stripeWebhookEvents = mock(StripeWebhookEventRepository::class.java)
    private val outboxEvents = mock(OutboxEventRepository::class.java)
    private val carrier = TestCarrier()
    private val carrierRegistry = CarrierRegistry(listOf(carrier), LogisticsProperties())
    private val clock = Clock.fixed(Instant.parse("2026-07-25T08:00:00Z"), ZoneOffset.UTC)
    private val transactionManager = object : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus =
            SimpleTransactionStatus()

        override fun commit(status: TransactionStatus) = Unit

        override fun rollback(status: TransactionStatus) = Unit
    }
    private val processor = ShipmentOutboxProcessor(
        orderRepository,
        shipmentRepository,
        shipmentItemRepository,
        carrierRegistry,
        eventPublisher,
        stripeWebhookEvents,
        outboxEvents,
        transactionManager,
        clock,
    )

    @Test
    fun `remote label result updates pending shipment and publishes event`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        val item = ShipmentItem(
            id = 20,
            shipment = shipment,
            orderItemId = 30,
            orderItemSnapshot = "product",
            quantity = 2,
        )
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(shipmentItemRepository.findAllByShipment_IdOrderById(10)).thenReturn(listOf(item))
        `when`(orderRepository.lockById(5)).thenReturn(
            OrderEntity(id = 5, customerId = 1, status = OrderStatus.PAID, paymentIntentId = "pi_remote_label"),
        )
        // 条件 UPDATE 命中（DB 层 LABEL_PENDING → LABEL_CREATED）；mock 返回 1 表示推进成功。
        `when`(
            shipmentRepository.markLabelCreated(
                10,
                ShipmentStatus.LABEL_PENDING,
                ShipmentStatus.LABEL_CREATED,
                "track-10",
                "TRACK-10",
                "https://carrier.test/label",
                "https://carrier.test/track/track-10",
            ),
        ).thenReturn(1)
        carrier.labelResponse = LabelResponse("https://carrier.test/label", " track-10 ")

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        // 承运商按 shipmentNo 作为幂等引用，且按整行分配构造 items。
        assertEquals("S-10", carrier.lastLabelRequest?.idempotencyReference)
        assertEquals(2, carrier.lastLabelRequest?.items?.single()?.quantity)
        // 状态推进走条件 UPDATE，事件只在推进成功（返回 1）时发布。
        verify(eventPublisher).publishInTx(
            "SHIPMENT",
            10,
            "SHIPMENT_LABEL_CREATED",
            "{\"shipmentId\":10}",
        )
    }

    @Test
    fun `carrier tracking collision can retry with the same shipment reference after the conflict clears`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING).apply { trackingNo = null }
        val other = mock(ShipmentIdentity::class.java)
        val self = mock(ShipmentIdentity::class.java)
        `when`(other.shipmentId).thenReturn(99L)
        `when`(self.shipmentId).thenReturn(10L)
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(orderRepository.lockById(5)).thenReturn(OrderEntity(id = 5, status = OrderStatus.PAID))
        `when`(shipmentRepository.findTrackingIdentities(CarrierCode.FOUR_PX, "TRACK-10"))
            .thenReturn(listOf(other), listOf(self))
        `when`(
            shipmentRepository.markLabelCreated(
                10, ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED,
                "TRACK-10", "TRACK-10", null, "https://carrier.test/track/TRACK-10",
            ),
        ).thenReturn(1)

        assertFailsWith<ShipmentStatusException> { processor.handle(10, "SHIPMENT_LABEL_REQUESTED") }
        val firstRequest = carrier.lastLabelRequest
        assertNull(shipment.trackingNo)
        assertEquals(emptyList(), carrier.cancelRequests)
        verify(eventPublisher, never()).publishInTx("SHIPMENT", 10, "SHIPMENT_LABEL_CREATED", "{\"shipmentId\":10}")

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        assertEquals("S-10", firstRequest?.idempotencyReference)
        assertEquals(firstRequest?.idempotencyReference, carrier.lastLabelRequest?.idempotencyReference)
        val writes = inOrder(shipmentRepository, eventPublisher)
        writes.verify(shipmentRepository, times(2)).lockTrackingNumber(CarrierCode.FOUR_PX, "TRACK-10")
        writes.verify(shipmentRepository).markLabelCreated(
            10, ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED,
            "TRACK-10", "TRACK-10", null, "https://carrier.test/track/TRACK-10",
        )
        writes.verify(eventPublisher).publishInTx("SHIPMENT", 10, "SHIPMENT_LABEL_CREATED", "{\"shipmentId\":10}")
    }

    @Test
    fun `retryable remote cancellation remains pending and throws`() {
        val shipment = shipment(ShipmentStatus.CANCEL_PENDING)
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        carrier.cancelResult = CancelLabelResult.RETRYABLE_FAILURE

        assertFailsWith<CarrierException> {
            processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")
        }

        assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
    }

    @Test
    fun `remote label job skips a refunded order`() {
        val shipment = shipment(ShipmentStatus.LABEL_PENDING)
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(orderRepository.lockById(5)).thenReturn(
            OrderEntity(id = 5, customerId = 1, status = top.foxball.shopmall.entity.jdbc.OrderStatus.REFUNDED),
        )

        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        assertEquals(ShipmentStatus.LABEL_PENDING, shipment.status)
        assertEquals(null, carrier.lastLabelRequest)
    }

    @Test
    fun `administrator cancellation waits for the in flight label and retries against its tracking number`() {
        val reason = "CUSTOMER_REQUEST"
        val order = OrderEntity(id = 5, customerId = 1, status = OrderStatus.PAID)
        val shipment = shipment(ShipmentStatus.LABEL_PENDING).apply { trackingNo = null }
        `when`(orderRepository.lockById(5)).thenReturn(order)
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(shipmentItemRepository.findAllByShipment_IdOrderById(10)).thenReturn(emptyList())
        `when`(
            shipmentRepository.markCancelledFromPending(10, ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED),
        ).thenAnswer {
            shipment.status = ShipmentStatus.CANCELLED
            1
        }
        `when`(shipmentItemRepository.releaseAllocatedByShipmentId(10, clock.instant(), reason)).thenReturn(1)
        carrier.beforeLabelResponse = {
            shipment.status = ShipmentStatus.CANCEL_PENDING
            shipment.cancelReason = reason
            processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")
            assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
            assertEquals(emptyList(), carrier.cancelRequests)
        }

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")
        assertEquals("TRACK-10", shipment.trackingNo)
        verify(eventPublisher).publishInTx("SHIPMENT", 10, "SHIPMENT_CANCEL_REQUESTED", "{\"shipmentId\":10}")

        carrier.cancelResult = CancelLabelResult.RETRYABLE_FAILURE
        assertFailsWith<CarrierException> { processor.handle(10, "SHIPMENT_CANCEL_REQUESTED") }
        assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
        verify(shipmentItemRepository, never()).releaseAllocatedByShipmentId(10, clock.instant(), reason)
        carrier.cancelResult = CancelLabelResult.CANCELLED_OR_NOT_FOUND
        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")
        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")

        assertEquals(List(2) { CancelLabelRequest("S-10", "TRACK-10") }, carrier.cancelRequests)
        assertEquals(ShipmentStatus.CANCELLED, shipment.status)
        verify(shipmentItemRepository).releaseAllocatedByShipmentId(10, clock.instant(), reason)
        verify(eventPublisher).publishInTx("SHIPMENT", 10, "SHIPMENT_CANCELLED", "{\"shipmentId\":10}")
    }

    @Test
    fun `replaying label creation after dispatch never calls the carrier again`() {
        val shipment = shipment(ShipmentStatus.IN_TRANSIT)
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(orderRepository.lockById(5)).thenReturn(
            OrderEntity(id = 5, customerId = 1, status = OrderStatus.SHIPPED),
        )

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        assertNull(carrier.lastLabelRequest)
    }

    @Test
    fun `late label after Stripe chargeback is stored and cancelled with a new reference`() {
        val pendingError = "全额拒付，待确认承运商面单已作废"
        val order = OrderEntity(id = 5, customerId = 1, status = OrderStatus.PAID)
        val shipment = shipment(ShipmentStatus.LABEL_PENDING).apply { trackingNo = null }
        `when`(orderRepository.lockById(5)).thenReturn(order)
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(shipmentItemRepository.findAllByShipment_IdOrderById(10)).thenReturn(emptyList())
        `when`(
            shipmentRepository.markCancelledFromPending(10, ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED),
        ).thenAnswer {
            shipment.status = ShipmentStatus.CANCELLED
            1
        }
        `when`(shipmentItemRepository.releaseAllocatedByShipmentId(10, clock.instant(), STRIPE_CHARGEBACK_LOST))
            .thenReturn(1, 0)
        carrier.labelResponse = LabelResponse("https://carrier.test/label", "TRACK-10")
        carrier.beforeLabelResponse = {
            order.status = OrderStatus.CANCELLED
            order.paymentStatus = OrderPaymentStatus.CANCELLED
            shipment.status = ShipmentStatus.CANCEL_PENDING
            shipment.cancelReason = STRIPE_CHARGEBACK_LOST
            shipment.lastTrackError = pendingError
            carrier.beforeLabelResponse = null
            carrier.lastLabelRequest = null
            processor.handle(10, "SHIPMENT_LABEL_REQUESTED")
            assertNull(carrier.lastLabelRequest)
            processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")
            assertEquals(ShipmentStatus.CANCELLED, shipment.status)
            assertNull(shipment.lastTrackError)
        }

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
        assertEquals("TRACK-10", shipment.trackingNo)
        assertEquals("https://carrier.test/label", shipment.carrierLabelUrl)
        assertEquals(pendingError, shipment.lastTrackError)
        verify(eventPublisher).publishInTx("SHIPMENT", 10, "SHIPMENT_CANCEL_REQUESTED", "{\"shipmentId\":10}")

        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")
        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")

        assertEquals(
            listOf(CancelLabelRequest("S-10", null), CancelLabelRequest("S-10", "TRACK-10", "cancel:S-10:TRACK-10")),
            carrier.cancelRequests,
        )
        assertEquals(ShipmentStatus.CANCELLED, shipment.status)
        assertNull(shipment.lastTrackError)
        verify(eventPublisher, times(2)).publishInTx("SHIPMENT", 10, "SHIPMENT_CANCELLED", "{\"shipmentId\":10}")
    }

    @Test
    fun `late label after administrator cancellation is voided without releasing allocation twice`() {
        val reason = "CUSTOMER_REQUEST"
        val shipment = shipment(ShipmentStatus.LABEL_PENDING).apply { trackingNo = null }
        `when`(orderRepository.lockById(5)).thenReturn(OrderEntity(id = 5, status = OrderStatus.PAID))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(shipmentRepository.markCancelledFromPending(10, ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED))
            .thenAnswer {
                shipment.status = ShipmentStatus.CANCELLED
                1
            }
        `when`(shipmentItemRepository.releaseAllocatedByShipmentId(10, clock.instant(), reason)).thenReturn(0)
        carrier.beforeLabelResponse = {
            // The old label was cancelled and its allocation already released before this label arrived.
            shipment.status = ShipmentStatus.CANCELLED
            shipment.cancelReason = reason
            shipment.trackingNo = "TRACK-OLD"
            shipment.trackingNoNormalized = "TRACK-OLD"
        }

        processor.handle(10, "SHIPMENT_LABEL_REQUESTED")

        assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
        assertEquals("TRACK-10", shipment.trackingNo)
        verify(eventPublisher).publishInTx("SHIPMENT", 10, "SHIPMENT_CANCEL_REQUESTED", "{\"shipmentId\":10}")

        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")

        assertEquals(ShipmentStatus.CANCELLED, shipment.status)
        assertEquals(listOf(CancelLabelRequest("S-10", "TRACK-10", "cancel:S-10:TRACK-10")), carrier.cancelRequests)
        assertNull(shipment.lastTrackError)
    }

    @Test
    fun `cancel response without tracking cannot close a Stripe chargeback shipment with a newly assigned tracking number`() {
        val shipment = shipment(ShipmentStatus.CANCEL_PENDING).apply {
            trackingNo = null
            cancelReason = STRIPE_CHARGEBACK_LOST
            lastTrackError = "全额拒付，待确认承运商面单已作废"
        }
        `when`(orderRepository.lockById(5)).thenReturn(OrderEntity(id = 5, customerId = 1, status = OrderStatus.CANCELLED))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        carrier.beforeCancelResponse = { shipment.trackingNo = "TRACK-10" }

        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")

        assertEquals(listOf(CancelLabelRequest("S-10", null)), carrier.cancelRequests)
        assertEquals(ShipmentStatus.CANCEL_PENDING, shipment.status)
        assertEquals("全额拒付，待确认承运商面单已作废", shipment.lastTrackError)
        verify(shipmentRepository, never())
            .markCancelledFromPending(10, ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED)
    }

    @Test
    fun `successful remote cancellation releases allocation and publishes event`() {
        val shipment = shipment(ShipmentStatus.CANCEL_PENDING).apply { cancelReason = "CUSTOMER_REQUEST" }
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(shipmentRepository.findOrderIdById(10)).thenReturn(5L)
        `when`(shipmentRepository.findByIdForUpdate(10)).thenReturn(shipment)
        `when`(orderRepository.lockById(5)).thenReturn(
            OrderEntity(id = 5, customerId = 1, status = top.foxball.shopmall.entity.jdbc.OrderStatus.PAID),
        )
        `when`(
            shipmentRepository.markCancelledFromPending(
                10,
                ShipmentStatus.CANCEL_PENDING,
                ShipmentStatus.CANCELLED,
            ),
        ).thenReturn(1)
        `when`(
            shipmentItemRepository.releaseAllocatedByShipmentId(
                10,
                clock.instant(),
                "CUSTOMER_REQUEST",
            ),
        ).thenReturn(1)

        processor.handle(10, "SHIPMENT_CANCEL_REQUESTED")

        // 条件 UPDATE 推进后释放分配；事件只在推进成功时发布。
        verify(eventPublisher).publishInTx(
            "SHIPMENT",
            10,
            "SHIPMENT_CANCELLED",
            "{\"shipmentId\":10}",
        )
    }

    private fun shipment(status: ShipmentStatus) = Shipment(
        id = 10,
        shipmentNo = "S-10",
        orderId = 5,
        carrierCode = CarrierCode.FOUR_PX,
        trackingNo = "TRACK-OLD",
        status = status,
        shippingAddress = OrderShippingAddress(
            name = "Recipient",
            phone = "+8613800000000",
            country = "CN",
            city = "Shanghai",
            address1 = "Road 1",
        ),
        createdBy = 1,
    )

    private class TestCarrier : Carrier {
        override val code = CarrierCode.FOUR_PX
        override val capabilities = CarrierCapabilities(remoteLabel = true, webhook = true, polling = true)
        var labelResponse = LabelResponse(null, "TRACK-10")
        var cancelResult = CancelLabelResult.CANCELLED_OR_NOT_FOUND
        var lastLabelRequest: LabelRequest? = null
        var beforeLabelResponse: (() -> Unit)? = null
        var beforeCancelResponse: (() -> Unit)? = null
        val cancelRequests = mutableListOf<CancelLabelRequest>()

        override fun createLabel(request: LabelRequest): LabelResponse {
            lastLabelRequest = request
            beforeLabelResponse?.invoke()
            return labelResponse
        }

        override fun cancelLabel(request: CancelLabelRequest): CancelLabelResult {
            cancelRequests += request
            beforeCancelResponse?.invoke()
            return cancelResult
        }

        override fun queryTracking(trackingNo: String): List<TrackingEvent> = emptyList()

        override fun parseWebhook(
            payload: ByteArray,
            headers: Map<String, List<String>>,
        ): List<TrackingEvent> = emptyList()

        override fun normalizeTrackingNo(trackingNo: String): String = trackingNo.uppercase()

        override fun trackingUrl(trackingNo: String): String = "https://carrier.test/track/$trackingNo"
    }
}
