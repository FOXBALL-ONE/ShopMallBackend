package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.times
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.AllocationStatus
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.NormalizedTrackingStatus
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.ShipmentTrack
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.entity.jdbc.TrackSource
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.ShipmentAllocationConflictException
import top.foxball.shopmall.handler.ShipmentNotFoundException
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.handler.TrackingNumberConflictException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.logistics.CancelLabelRequest
import top.foxball.shopmall.logistics.CancelLabelResult
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierCapabilities
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.logistics.LabelRequest
import top.foxball.shopmall.logistics.LabelResponse
import top.foxball.shopmall.logistics.TrackingEvent
import top.foxball.shopmall.repository.LogisticsIdempotencyRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentTrackRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.PaymentInventoryService
import top.foxball.shopmall.service.impl.ShipmentOutboxProcessor
import top.foxball.shopmall.service.impl.OutboxDeliveryMarkers
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@ActiveProfiles("test")
@Transactional
@org.springframework.test.context.bean.override.mockito.MockitoBean(
    name = "redisMessageListenerContainer", types = [org.springframework.data.redis.listener.RedisMessageListenerContainer::class],
)
@org.springframework.test.context.bean.override.mockito.MockitoBean(
    name = "loggingSettingsMessageListenerContainer", types = [org.springframework.data.redis.listener.RedisMessageListenerContainer::class],
)
class ShipmentServiceIntegrationTest @Autowired constructor(
    private val shipmentService: ShipmentService,
    private val shipmentOutboxProcessor: ShipmentOutboxProcessor,
    private val userRepository: UserRepository,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val shipmentRepository: ShipmentRepository,
    private val shipmentItemRepository: ShipmentItemRepository,
    private val logisticsIdempotencyRepository: LogisticsIdempotencyRepository,
    private val outboxEventRepository: top.foxball.shopmall.repository.OutboxEventRepository,
    private val stripeWebhookEventRepository: top.foxball.shopmall.repository.StripeWebhookEventRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val productRepository: ProductRepository,
    private val variantRepository: ProductVariantRepository,
    private val paymentInventory: PaymentInventoryService,
    private val logisticsProperties: LogisticsProperties,
    private val jdbcTemplate: JdbcTemplate,
    private val shipmentRecovery: ShipmentRecoveryService,
    private val replayAudits: PaymentTaskReplayAuditRepository,
    private val entityManager: EntityManager,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @MockitoSpyBean
    private lateinit var shipmentTrackRepository: ShipmentTrackRepository

    @MockitoSpyBean
    private lateinit var carrierRegistry: CarrierRegistry

    @Test
    fun `building and reloading a shipment preserves the full long order line snapshot`() {
        val snapshot = """{"name":"Winter coat","attributes":{"material":"${"纤".repeat(750)}",
            |"care":"${"c".repeat(750)}","description":"${"d".repeat(750)}"}}""".trimMargin()
        val fixture = createFixture("long-snapshot", snapshot = snapshot)
        assertTrue(snapshot.length > 2000)

        val created = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-LONG-SNAPSHOT", listOf(fixture.orderItemId),
            listOf(1), null, fixture.adminId, "create-long-snapshot",
        )
        assertEquals(snapshot, created.items.single().orderItemSnapshot)

        entityManager.clear()
        val reloaded = shipmentService.getAdmin(created.shipment.shipmentNo, fixture.adminId)
        assertEquals(snapshot, reloaded.items.single().orderItemSnapshot)
        val stored = jdbcTemplate.queryForObject(
            "select order_item_snapshot from shipment_items where order_item_id = ?",
            String::class.java,
            fixture.orderItemId,
        )
        assertEquals("""{"snapshotSource":"order_item"}""", stored)
    }

    @ParameterizedTest
    @EnumSource(OutboxEvent.Status::class, names = ["NEEDS_REPLAY", "DEAD"])
    fun `failed dispatch notice is filterable and replays the original with an audit`(failureStatus: OutboxEvent.Status) {
        val fixture = createFixture("notice-${failureStatus.name.lowercase().replace('_', '-')}")
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-NOTICE-${failureStatus.name}", listOf(fixture.orderItemId),
            listOf(1), null, fixture.adminId, "create-notice",
        ).shipment
        val shipmentId = requireNotNull(shipment.id)
        stubTrackingInsert(shipmentId)
        shipmentService.dispatchShipment(shipment.shipmentNo, null, fixture.adminId, "dispatch-notice")
        val eventType = "SHIPMENT_DISPATCHED"
        val published = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
            "SHIPMENT", shipmentId, eventType,
        ).single()
        val taskId = requireNotNull(published.id)
        published.status = failureStatus
        published.lastErrorCode = "NotificationUnavailable"
        published.attempts = 8
        outboxEventRepository.saveAndFlush(published)
        val errors = AdminShipmentQuery(orderNo = fixture.orderNo, hasError = true)

        assertEquals(listOf(shipmentId), shipmentService.listAdmin(fixture.adminId, errors).content.map { it.shipment.id })
        val detail = shipmentRecovery.get(fixture.adminId, shipment.shipmentNo)
        assertEquals(ShipmentRecoveryStatus(true, failureStatus, "NotificationUnavailable", eventType), detail)

        val reason = "Mail transport recovered"
        val replay = shipmentRecovery.retry(fixture.adminId, shipment.shipmentNo, reason)
        assertEquals(ShipmentRecoveryStatus(false, OutboxEvent.Status.PENDING, null, eventType), replay)
        entityManager.flush()
        entityManager.clear()
        val task = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
            "SHIPMENT", shipmentId, eventType,
        ).single()
        assertEquals(taskId, task.id)
        assertEquals(0, task.attempts)
        assertEquals(published.payload, task.payload)
        assertTrue(shipmentService.listAdmin(fixture.adminId, errors).isEmpty)
        val audit = replayAudits.findAll().single { it.taskId == taskId }
        assertEquals(fixture.adminId, audit.operatorId)
        assertEquals(reason, audit.reason)
        assertEquals(failureStatus, audit.previousStatus)
        assertEquals(8, audit.previousAttempts)
    }

    @Test
    fun `dispute already received blocks manual dispatch until Stripe resolves it`() {
        val fixture = createFixture("payment-dispute")
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        order.paymentIntentId = "pi_dispute_shipping"
        orderRepository.saveAndFlush(order)
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-DISPUTE", listOf(fixture.orderItemId), listOf(1),
            null, fixture.adminId, "create-dispute-shipment",
        ).shipment
        val shipmentId = requireNotNull(shipment.id)
        stubTrackingInsert(shipmentId)
        val received = stripeWebhookEventRepository.saveAndFlush(
            StripeWebhookEvent(
                eventId = "evt_dispute_shipping", eventType = "charge.dispute.created",
                paymentIntentId = order.paymentIntentId,
            ),
        )
        val dispatchBlocked = assertFailsWith<OrderStatusException> {
            shipmentService.dispatchShipment(shipment.shipmentNo, null, fixture.adminId, "dispatch-dispute")
        }
        val deliveryBlocked = assertFailsWith<OrderStatusException> {
            shipmentService.markManualDelivered(
                shipment.shipmentNo, null, "parcel received", fixture.adminId, "deliver-dispute",
            )
        }
        assertTrue(dispatchBlocked.message.orEmpty().contains("Stripe 支付争议"))
        assertEquals(dispatchBlocked.message, deliveryBlocked.message)
        assertEquals(ShipmentStatus.LABEL_CREATED, shipmentRepository.findById(shipmentId).orElseThrow().status)
        assertEquals(OrderStatus.PAID, orderRepository.findStatusById(fixture.orderId))

        received.processedAt = LocalDateTime.of(2026, 11, 22, 12, 0)
        stripeWebhookEventRepository.saveAndFlush(received)
        val review = outboxEventRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = fixture.orderId, eventType = "PAYMENT_DISPUTE",
                status = OutboxEvent.Status.NEEDS_REPLAY,
            ),
        )
        val reviewBlocked = assertFailsWith<OrderStatusException> {
            shipmentService.dispatchShipment(shipment.shipmentNo, null, fixture.adminId, "dispatch-dispute")
        }
        assertEquals(dispatchBlocked.message, reviewBlocked.message)
        review.status = OutboxEvent.Status.ACKNOWLEDGED
        outboxEventRepository.saveAndFlush(review)
        val dispatched = shipmentService.dispatchShipment(shipment.shipmentNo, null, fixture.adminId, "dispatch-dispute")
        assertEquals(ShipmentStatus.IN_TRANSIT, dispatched.shipment.status)
        assertEquals(OrderStatus.SHIPPED, orderRepository.findStatusById(fixture.orderId))
    }

    @Test
    fun `manual shipment is replayed idempotently and dispatches the order`() {
        val fixture = createFixture("dispatch")

        val first = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-DISPATCH",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-dispatch",
        )
        val replayed = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-DISPATCH",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-dispatch",
        )

        assertEquals(first.shipment.shipmentNo, replayed.shipment.shipmentNo)
        assertEquals(1, shipmentRepository.findAllByOrderIdOrderByCreatedAtAsc(fixture.orderId).size)

        val dispatched = shipmentService.dispatchShipment(
            shipmentNo = first.shipment.shipmentNo,
            note = "handed to carrier",
            adminId = fixture.adminId,
            idempotencyKey = "dispatch-1",
        ).shipment
        val sameKey = shipmentService.dispatchShipment(first.shipment.shipmentNo, "handed to carrier", fixture.adminId, "dispatch-1")
        val newKey = shipmentService.dispatchShipment(first.shipment.shipmentNo, null, fixture.adminId, "dispatch-2")

        assertEquals(OrderStatus.SHIPPED, orderRepository.findStatusById(fixture.orderId))
        assertEquals(ShipmentStatus.IN_TRANSIT, dispatched.status)
        assertNotNull(dispatched.shippedAt)
        assertEquals(dispatched.shippedAt, sameKey.shipment.shippedAt)
        assertEquals(dispatched.shippedAt, newKey.shipment.shippedAt)
        assertEquals(
            1,
            outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                "SHIPMENT", requireNotNull(dispatched.id), "SHIPMENT_DISPATCHED",
            ).size,
        )
        assertEquals(
            1,
            outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", fixture.orderId, "SHIPPED").size,
        )
    }

    @Test
    fun `refunded shipped order cannot create or dispatch an unshipped shipment`() {
        val fixture = createFixture("refunded-shipment")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-REFUNDED-SHIPMENT",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-refunded-shipment",
        )
        val order = orderRepository.findById(fixture.orderId).orElseThrow().apply {
            status = OrderStatus.SHIPPED
            paymentStatus = OrderPaymentStatus.REFUNDED
        }
        orderRepository.saveAndFlush(order)

        val options = shipmentService.shipmentOptions(fixture.orderNo, fixture.adminId)
        assertFalse(options.canCreate)
        assertFalse(options.canDispatch)
        val dispatchError = assertFailsWith<ShipmentStatusException> {
            shipmentService.dispatchShipment(
                shipmentNo = created.shipment.shipmentNo,
                note = null,
                adminId = fixture.adminId,
                idempotencyKey = "dispatch-refunded-shipment",
            )
        }
        val createError = assertFailsWith<OrderStatusException> {
            shipmentService.createShipment(
                orderNo = fixture.orderNo,
                carrierCode = CarrierCode.MANUAL,
                trackingNo = "TRACK-REFUNDED-SHIPMENT-2",
                orderItemIds = listOf(fixture.orderItemId),
                quantities = listOf(1),
                note = null,
                adminId = fixture.adminId,
                idempotencyKey = "create-refunded-shipment-2",
            )
        }
        assertEquals(options.blockReason, dispatchError.message)
        assertEquals(options.blockReason, createError.message)
        assertEquals(
            ShipmentStatus.LABEL_CREATED,
            shipmentRepository.findById(requireNotNull(created.shipment.id)).orElseThrow().status,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["refund-notice", "pending-notice", "refund-failed", "partial-refund"])
    fun `alipay funding hold blocks an unshipped parcel and preserves tracking on a dispatched parcel`(hold: String) {
        val fixture = createFixture("alipay-hold-$hold")
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        val unshippedItemId = requireNotNull(saveOrderItem(order, variantId = 11).id)
        val unallocatedItemId = requireNotNull(saveOrderItem(order, variantId = 12).id)
        val created = listOf(fixture.orderItemId, unshippedItemId).mapIndexed { index, itemId ->
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-ALIPAY-$hold-$index", listOf(itemId),
                listOf(1), null, fixture.adminId, "create-alipay-$index",
            ).shipment
        }
        val shipped = shipmentService.dispatchShipment(
            created[0].shipmentNo, null, fixture.adminId, "dispatch-alipay-first",
        ).shipment
        val unshipped = created[1]
        val shipmentId = requireNotNull(shipped.id)
        val unshippedId = requireNotNull(unshipped.id)
        val eventTime = requireNotNull(shipped.shippedAt).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)
        val tracking = TrackingEvent(
            trackingNo = requireNotNull(shipped.trackingNo),
            carrierEventId = "alipay-out-for-delivery",
            statusCode = "OUT_FOR_DELIVERY",
            normalizedStatus = NormalizedTrackingStatus.OUT_FOR_DELIVERY,
            occurredAt = eventTime,
            location = null,
            description = null,
            raw = null,
        )
        orderRepository.findById(fixture.orderId).orElseThrow().apply {
            paymentProvider = "alipay"
            paymentStatus = OrderPaymentStatus.PAID
            when (hold) {
                "refund-notice" -> alipayRefundObservedAt = LocalDateTime.ofInstant(eventTime, ZoneOffset.UTC)
                "pending-notice" -> alipayNoticePendingAt = LocalDateTime.ofInstant(eventTime, ZoneOffset.UTC)
                "refund-failed" -> paymentStatus = OrderPaymentStatus.REFUND_FAILED
                "partial-refund" -> paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
            }
            orderRepository.saveAndFlush(this)
        }
        for (trackedShipmentId in listOf(shipmentId, unshippedId)) {
            doAnswer { invocation ->
                val event = invocation.getArgument<TrackingEvent>(1)
                shipmentTrackRepository.saveAndFlush(
                    ShipmentTrack(
                        shipment = shipmentRepository.getReferenceById(trackedShipmentId),
                        carrierEventId = event.carrierEventId,
                        statusCode = event.statusCode,
                        normalizedStatus = event.normalizedStatus,
                        source = invocation.getArgument<TrackSource>(2),
                        occurredAt = event.occurredAt,
                    ),
                )
                true
            }.`when`(shipmentTrackRepository).insertOnConflictDoNothing(
                eq(trackedShipmentId), any(TrackingEvent::class.java) ?: tracking, any(TrackSource::class.java) ?: TrackSource.WEBHOOK,
            )
        }

        shipmentService.handleTrackingEvent(CarrierCode.MANUAL, tracking, TrackSource.WEBHOOK)
        assertEquals(ShipmentStatus.OUT_FOR_DELIVERY, shipmentRepository.findById(shipmentId).orElseThrow().status)
        shipmentService.markManualDelivered(
            shipped.shipmentNo, eventTime.plusSeconds(1), "parcel received", fixture.adminId, "sign-alipay-shipped",
        )
        assertEquals(ShipmentStatus.DELIVERED, shipmentRepository.findById(shipmentId).orElseThrow().status)

        assertFailsWith<OrderStatusException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-ALIPAY-NEW-$hold", listOf(unallocatedItemId), listOf(1),
                null, fixture.adminId, "create-alipay-blocked",
            )
        }
        assertFailsWith<ShipmentStatusException> {
            shipmentService.dispatchShipment(unshipped.shipmentNo, null, fixture.adminId, "dispatch-alipay-blocked")
        }
        assertFailsWith<ShipmentStatusException> {
            shipmentService.handleTrackingEvent(
                CarrierCode.MANUAL,
                tracking.copy(trackingNo = requireNotNull(unshipped.trackingNo), carrierEventId = "alipay-auto-dispatch"),
                TrackSource.WEBHOOK,
            )
        }
        assertEquals(ShipmentStatus.LABEL_CREATED, shipmentRepository.findById(unshippedId).orElseThrow().status)
    }

    @ParameterizedTest
    @CsvSource("alipay, true", "alipay, false", "stripe, true", "stripe, false")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `remote label stops before carrier call or is cancelled when funding changes during creation`(
        provider: String,
        beforeCall: Boolean,
    ) {
        val suffix = "$provider-label-$beforeCall"
        val disputeEventId = "evt_$suffix"
        val carrier = mock(Carrier::class.java)
        `when`(carrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = false, polling = false))
        doReturn(carrier).`when`(carrierRegistry).find(CarrierCode.FOUR_PX)
        doReturn(carrier).`when`(carrierRegistry).require(CarrierCode.FOUR_PX)
        val (fixture, shipment) = requireNotNull(transactions.execute {
            val fixture = createFixture(suffix)
            orderRepository.findById(fixture.orderId).orElseThrow().apply {
                paymentProvider = provider
                paymentStatus = OrderPaymentStatus.PAID
                if (provider == "stripe") paymentIntentId = "pi_$suffix"
            }
            fixture to shipmentService.createShipment(
                fixture.orderNo, CarrierCode.FOUR_PX, null, listOf(fixture.orderItemId), listOf(1),
                null, fixture.adminId, "remote-label",
            ).shipment
        })
        val shipmentId = requireNotNull(shipment.id)
        val holdFunds = {
            transactions.executeWithoutResult {
                val order = requireNotNull(orderRepository.lockById(fixture.orderId))
                if (provider == "alipay") {
                    order.alipayRefundObservedAt = LocalDateTime.of(2026, 11, 22, 12, 0)
                } else {
                    stripeWebhookEventRepository.saveAndFlush(
                        StripeWebhookEvent(
                            eventId = disputeEventId, eventType = "charge.dispute.created",
                            paymentIntentId = order.paymentIntentId,
                        ),
                    )
                }
            }
        }
        val request = LabelRequest(
            shipment.shipmentNo, requestedTrackingNo = null, shippingAddress = shipment.shippingAddress, items = emptyList(),
        )
        val trackingNo = "TRACK-$suffix"
        doAnswer {
            holdFunds()
            LabelResponse("https://carrier.test/label", trackingNo)
        }.`when`(carrier).createLabel(any(LabelRequest::class.java) ?: request)
        `when`(carrier.normalizeTrackingNo(trackingNo)).thenReturn(trackingNo.uppercase())
        val cancelRequest = CancelLabelRequest(shipment.shipmentNo, trackingNo, "cancel:${shipment.shipmentNo}:$trackingNo")

        try {
            if (beforeCall) {
                holdFunds()
                val rejection = assertFailsWith<ShipmentStatusException> {
                    shipmentOutboxProcessor.handle(shipmentId, "SHIPMENT_LABEL_REQUESTED")
                }
                assertTrue(rejection.message.orEmpty().contains("创建远程面单"))
            } else {
                shipmentOutboxProcessor.handle(shipmentId, "SHIPMENT_LABEL_REQUESTED")
            }
            verify(carrier, times(if (beforeCall) 0 else 1)).createLabel(any(LabelRequest::class.java) ?: request)
            val current = shipmentRepository.findById(shipmentId).orElseThrow()
            assertEquals(if (beforeCall) ShipmentStatus.LABEL_PENDING else ShipmentStatus.CANCEL_PENDING, current.status)
            assertEquals(if (beforeCall) null else trackingNo, current.trackingNo)
            assertNull(current.carrierLabelUrl)
            assertNull(current.trackingUrl)
            assertTrue(outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                "SHIPMENT", shipmentId, "SHIPMENT_LABEL_CREATED",
            ).isEmpty())
            if (!beforeCall) {
                assertEquals(1, outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                    "SHIPMENT", shipmentId, "SHIPMENT_CANCEL_REQUESTED",
                ).size)
                `when`(carrier.cancelLabel(cancelRequest)).thenReturn(
                    CancelLabelResult.RETRYABLE_FAILURE, CancelLabelResult.CANCELLED_OR_NOT_FOUND,
                )
                assertFailsWith<top.foxball.shopmall.handler.CarrierException> {
                    shipmentOutboxProcessor.handle(shipmentId, "SHIPMENT_CANCEL_REQUESTED")
                }
                assertEquals(ShipmentStatus.CANCEL_PENDING, shipmentRepository.findById(shipmentId).orElseThrow().status)
                repeat(2) { shipmentOutboxProcessor.handle(shipmentId, "SHIPMENT_CANCEL_REQUESTED") }
                verify(carrier, times(2)).cancelLabel(cancelRequest)
                assertEquals(ShipmentStatus.CANCELLED, shipmentRepository.findById(shipmentId).orElseThrow().status)
                assertEquals(
                    AllocationStatus.RELEASED,
                    shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId).single().allocationStatus,
                )
            }
        } finally {
            transactions.executeWithoutResult {
                if (provider == "stripe") stripeWebhookEventRepository.deleteById(disputeEventId)
                logisticsIdempotencyRepository.deleteAllByShipmentId(shipmentId)
                shipmentItemRepository.deleteAllByShipmentId(shipmentId)
                shipmentRepository.deleteById(shipmentId)
                outboxEventRepository.deleteAllByAggregateTypeAndAggregateIdIn("SHIPMENT", listOf(shipmentId))
                orderItemRepository.deleteAllByOrderId(fixture.orderId)
                orderRepository.deleteById(fixture.orderId)
                userRepository.deleteById(fixture.adminId)
            }
        }
    }

    @Test
    fun `cancelling manual shipment releases allocation for replacement`() {
        val fixture = createFixture("cancel")
        val first = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-CANCEL-1",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-cancel-1",
        )

        val cancelled = shipmentService.cancelShipment(
            shipmentNo = first.shipment.shipmentNo,
            reason = "replace damaged label",
            adminId = fixture.adminId,
            idempotencyKey = "cancel-1",
        )
        val released = cancelled.items.single()
        assertEquals(AllocationStatus.RELEASED, released.allocationStatus)
        assertEquals("replace damaged label", released.releaseReason)
        val replacement = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-CANCEL-2",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-cancel-2",
        )

        assertEquals(ShipmentStatus.LABEL_CREATED, replacement.shipment.status)
        assertEquals(2, shipmentRepository.findAllByOrderIdOrderByCreatedAtAsc(fixture.orderId).size)
    }

    @Test
    fun `historical shipped order without shipment detail cannot create a second parcel`() {
        val fixture = createFixture("historical-shipped")
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        order.status = OrderStatus.SHIPPED
        order.shippedAt = Instant.parse("2024-04-12T10:00:00Z")
        orderRepository.saveAndFlush(order)

        val options = shipmentService.shipmentOptions(fixture.orderNo, fixture.adminId)
        assertEquals(false, options.canCreate)
        assertTrue(options.canDispatch)
        assertEquals("订单已有历史发货记录，不能重复创建运单", options.blockReason)
        assertTrue(orderRepository.findFulfillmentPendingIds(listOf(fixture.orderId)).isEmpty())
        assertFailsWith<ForbiddenException> { shipmentService.shipmentOptions(fixture.orderNo, order.customerId) }
        val failure = assertFailsWith<OrderStatusException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-HISTORICAL-SHIPMENT",
                listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "historical-create",
            )
        }
        assertEquals(options.blockReason, failure.message)
        assertEquals(0L, shipmentRepository.countByOrderId(fixture.orderId))
    }

    @Test
    fun `existing shipment still dispatches when only the order records historical shipping`() {
        val fixture = createFixture("historical-existing")
        val parcel = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-HISTORICAL-EXISTING",
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "historical-existing-create",
        ).shipment
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        order.status = OrderStatus.SHIPPED
        orderRepository.saveAndFlush(order)
        val options = shipmentService.shipmentOptions(fixture.orderNo, fixture.adminId)
        assertFalse(options.canCreate)
        assertTrue(options.canDispatch)

        val dispatched = shipmentService.dispatchShipment(
            parcel.shipmentNo, null, fixture.adminId, "historical-existing-dispatch",
        )
        assertEquals(ShipmentStatus.IN_TRANSIT, dispatched.shipment.status)
    }

    @Test
    fun `cancelled shipment tracking number remains reserved after reissue`() {
        val fixture = createFixture("tracking-reissue")
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "  case-track-1  ",
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "tracking-first",
        ).shipment
        shipmentService.cancelShipment(
            shipment.shipmentNo, "tracking correction", fixture.adminId, "tracking-cancel",
        )

        assertFailsWith<TrackingNumberConflictException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "CASE-TRACK-1",
                listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "tracking-reissue-same",
            )
        }
        val reissued = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "CASE-TRACK-2",
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "tracking-reissue-new",
        )
        assertEquals(ShipmentStatus.LABEL_CREATED, reissued.shipment.status)
    }

    @Test
    fun `shipment creation enforces carrier tracking rules and full line quantities`() {
        val fixture = createFixture("shipment-constraints", quantity = 2)
        val carrier = mock(Carrier::class.java)
        `when`(carrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = false, polling = false))
        doReturn(carrier).`when`(carrierRegistry).find(CarrierCode.FOUR_PX)
        val options = shipmentService.shipmentOptions(fixture.orderNo, fixture.adminId)
        assertTrue(options.canCreate)
        assertTrue(options.canDispatch)
        assertNull(options.blockReason)
        assertEquals(
            listOf(ShipmentCarrierOption(CarrierCode.MANUAL, true), ShipmentCarrierOption(CarrierCode.FOUR_PX, false)),
            options.carriers,
        )

        assertFailsWith<ParamErrorException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "  ", listOf(fixture.orderItemId), listOf(2),
                null, fixture.adminId, "constraints-manual",
            )
        }
        assertFailsWith<ParamErrorException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.FOUR_PX, "PREASSIGNED", listOf(fixture.orderItemId), listOf(2),
                null, fixture.adminId, "constraints-remote",
            )
        }
        assertFailsWith<ParamErrorException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "ß".repeat(33), listOf(fixture.orderItemId), listOf(2),
                null, fixture.adminId, "constraints-normalized-length",
            )
        }
        assertFailsWith<ParamErrorException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-PARTIAL", listOf(fixture.orderItemId), listOf(1),
                null, fixture.adminId, "constraints-quantity",
            )
        }
    }

    @Test
    fun `manual signing rejects ignored occurred_at for a label without shipped time`() {
        val fixture = createFixture("manual-signing-time")
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-MANUAL-SIGNING-TIME",
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "manual-signing-time-create",
        ).shipment
        stubTrackingInsert(requireNotNull(shipment.id))

        val error = assertFailsWith<ParamErrorException> {
            shipmentService.markManualDelivered(
                shipment.shipmentNo,
                Instant.parse("2024-04-12T10:00:00Z"),
                "historical handoff cannot be inferred",
                fixture.adminId,
                "manual-signing-time-rejected",
            )
        }
        assertEquals("尚未记录发货时间的运单只能按当前时间签收，请省略 occurred_at", error.message)

        val dispatched = shipmentService.dispatchShipment(
            shipment.shipmentNo, null, fixture.adminId, "manual-signing-time-dispatch",
        ).shipment
        val deliveredAt = requireNotNull(dispatched.shippedAt).plusSeconds(1)
        val delivered = shipmentService.markManualDelivered(
            shipment.shipmentNo, deliveredAt, "historic delivery confirmation", fixture.adminId,
            "manual-signing-time-valid",
        )
        assertEquals(ShipmentStatus.DELIVERED, delivered.shipment.status)
        assertEquals(deliveredAt, delivered.shipment.deliveredAt)
        assertTrue(deliveredAt.isAfter(requireNotNull(dispatched.shippedAt)))
    }

    @Test
    fun `manual signing without occurred_at records current time for a historical label`() {
        val fixture = createFixture("manual-signing-current")
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-MANUAL-SIGNING-CURRENT",
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "manual-signing-current-create",
        ).shipment
        stubTrackingInsert(requireNotNull(shipment.id))
        val before = Instant.now()

        val delivered = shipmentService.markManualDelivered(
            shipment.shipmentNo, null, "signed at the warehouse", fixture.adminId,
            "manual-signing-current-deliver",
        )

        assertEquals(ShipmentStatus.DELIVERED, delivered.shipment.status)
        assertNotNull(delivered.shipment.deliveredAt)
        assertTrue(delivered.shipment.deliveredAt!! >= before)
        assertTrue(delivered.shipment.deliveredAt!! <= Instant.now().plusSeconds(1))
    }

    @Test
    fun `unknown webhook retries only while a label outbox task is active`() {
        val fixture = createFixture("webhook-association")
        val remoteCarrier = mock(Carrier::class.java)
        val trackingNo = "UNRELATED-TRACKING-NO"
        `when`(remoteCarrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = true, polling = false))
        `when`(remoteCarrier.normalizeTrackingNo(trackingNo)).thenReturn(trackingNo)
        doReturn(remoteCarrier).`when`(carrierRegistry).find(CarrierCode.TRACK17)
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.TRACK17, null,
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "webhook-association-create",
        ).shipment
        val task = outboxEventRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
            "SHIPMENT", requireNotNull(shipment.id), "SHIPMENT_LABEL_REQUESTED",
        ) ?: error("label request should create an outbox task")
        task.status = OutboxEvent.Status.DEAD
        outboxEventRepository.saveAndFlush(task)
        val event = TrackingEvent(
            trackingNo = trackingNo,
            carrierEventId = "unrelated-webhook",
            statusCode = "IN_TRANSIT",
            normalizedStatus = NormalizedTrackingStatus.IN_TRANSIT,
            location = null,
            description = null,
            occurredAt = Instant.parse("2026-08-20T12:00:00Z"),
            raw = null,
        )

        for (inactiveStatus in listOf(OutboxEvent.Status.DEAD, OutboxEvent.Status.NEEDS_REPLAY, OutboxEvent.Status.ACKNOWLEDGED)) {
            task.status = inactiveStatus
            outboxEventRepository.saveAndFlush(task)
            shipmentService.handleTrackingEvent(CarrierCode.TRACK17, event, TrackSource.WEBHOOK)
        }

        task.status = OutboxEvent.Status.SENT
        outboxEventRepository.saveAndFlush(task)
        assertFailsWith<TrackingAssociationPendingException> {
            shipmentService.handleTrackingEvent(
                CarrierCode.TRACK17,
                event.copy(carrierEventId = "active-webhook"),
                TrackSource.WEBHOOK,
            )
        }
        assertTrue(shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(requireNotNull(shipment.id)).isEmpty())
    }

    @Test
    fun `dispatch schedules the first poll using configured initial delay`() {
        val fixture = createFixture("poll-initial-delay")
        val carrier = mock(Carrier::class.java)
        val trackingNo = "TRACK-POLL-INITIAL-DELAY"
        `when`(carrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = false, polling = true))
        doReturn(carrier).`when`(carrierRegistry).find(CarrierCode.FOUR_PX)
        doReturn(carrier).`when`(carrierRegistry).require(CarrierCode.FOUR_PX)
        val created = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.FOUR_PX, null,
            listOf(fixture.orderItemId), listOf(1), null, fixture.adminId, "poll-initial-delay-create",
        ).shipment
        val delaySeconds = 37L
        val originalDelay = logisticsProperties.pollInitialDelaySeconds
        logisticsProperties.pollInitialDelaySeconds = delaySeconds
        try {
            assertEquals(1, shipmentRepository.markLabelCreated(
                requireNotNull(created.id), ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED,
                trackingNo, trackingNo, null, null,
            ))
            val beforeDispatch = Instant.now()
            shipmentService.dispatchShipment(
                created.shipmentNo, null, fixture.adminId, "poll-initial-delay-dispatch",
            )
            val scheduled = shipmentRepository.findById(requireNotNull(created.id)).orElseThrow().nextTrackPollAt
            assertNotNull(scheduled)
            assertTrue(scheduled >= beforeDispatch.plusSeconds(delaySeconds))
            assertTrue(scheduled <= Instant.now().plusSeconds(delaySeconds + 1))
        } finally {
            logisticsProperties.pollInitialDelaySeconds = originalDelay
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `concurrent creates with the same normalized tracking number keep one owner`() {
        val firstFixture = createFixture("tracking-concurrent-first")
        val secondFixture = createFixture("tracking-concurrent-second")
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(firstFixture, secondFixture).mapIndexed { index, fixture ->
                executor.submit<Result<ShipmentDetails>> {
                    start.await(10, SECONDS)
                    runCatching {
                        transactions.execute {
                            shipmentService.createShipment(
                                fixture.orderNo,
                                CarrierCode.MANUAL,
                                "  concurrent-track-owner  ",
                                listOf(fixture.orderItemId),
                                listOf(1),
                                null,
                                fixture.adminId,
                                "tracking-concurrent-$index",
                            )
                        }
                    }
                }
            }
            start.countDown()
            val completed = results.map { it.get(20, SECONDS) }
            assertEquals(1, completed.count { it.isSuccess })
            assertEquals(1, completed.count { it.isFailure })
            assertTrue(completed.single { it.isFailure }.exceptionOrNull() is TrackingNumberConflictException)
            assertEquals(
                1,
                shipmentRepository.findTrackingIdentities(CarrierCode.MANUAL, "CONCURRENT-TRACK-OWNER").size,
            )
        } finally {
            executor.shutdownNow()
            transactions.executeWithoutResult {
                val fixtures = listOf(firstFixture, secondFixture)
                val orderIds = fixtures.map { it.orderId }
                val shipmentIds = shipmentRepository.findIdsByOrderIdIn(orderIds)
                if (shipmentIds.isNotEmpty()) {
                    shipmentIds.forEach(logisticsIdempotencyRepository::deleteAllByShipmentId)
                    shipmentItemRepository.deleteAllByShipmentIdIn(shipmentIds)
                    shipmentRepository.deleteAllByIdIn(shipmentIds)
                }
                orderItemRepository.deleteAllByOrderIdIn(orderIds)
                orderRepository.deleteAllByIdIn(orderIds)
                userRepository.deleteAllById(fixtures.map { it.adminId })
            }
        }
    }

    @Test
    fun `legacy tracking collisions neither disclose shipments nor apply a callback to either owner`() {
        val first = createFixture("legacy-tracking-first")
        val second = createFixture("legacy-tracking-second")
        val trackingNo = "TRACK-LEGACY-COLLISION"
        val firstShipment = shipmentService.createShipment(
            first.orderNo, CarrierCode.MANUAL, trackingNo, listOf(first.orderItemId), listOf(1),
            null, first.adminId, "legacy-tracking-first",
        ).shipment
        val otherOrder = orderRepository.findById(second.orderId).orElseThrow()
        otherOrder.customerId = 101
        val otherShipment = shipmentRepository.saveAndFlush(
            Shipment(
                shipmentNo = "LEGACY-TRACKING-SECOND",
                orderId = second.orderId,
                status = ShipmentStatus.CANCELLED,
                trackingNo = trackingNo.lowercase(),
                trackingNoNormalized = trackingNo,
                shippingAddress = otherOrder.shippingAddress.copySnapshot(),
                createdBy = second.adminId,
            ),
        )

        for (viewer in listOf(100L, 101L, first.adminId)) {
            assertFailsWith<ShipmentNotFoundException> {
                shipmentService.trackByTrackingNumber(CarrierCode.MANUAL, trackingNo.lowercase(), viewer)
            }
        }
        assertEquals(firstShipment.id, shipmentService.getCustomer(first.orderNo, firstShipment.shipmentNo, 100L).shipment.id)
        shipmentService.handleTrackingEvent(
            CarrierCode.MANUAL,
            TrackingEvent(
                trackingNo, "ambiguous-callback", "IN_TRANSIT", NormalizedTrackingStatus.IN_TRANSIT,
                null, null, Instant.now(), null,
            ),
            TrackSource.WEBHOOK,
        )
        for (id in listOf(requireNotNull(firstShipment.id), requireNotNull(otherShipment.id))) {
            assertTrue(shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(id).isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `only the winning dispatch or cancellation can change allocations and record side effects`(dispatchFirst: Boolean) {
        val suffix = if (dispatchFirst) "dispatch-wins" else "cancel-wins"
        val (fixture, shipment) = requireNotNull(transactions.execute {
            val fixture = createFixture(suffix)
            fixture to shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-$suffix", listOf(fixture.orderItemId), listOf(1),
                null, fixture.adminId, "create",
            ).shipment
        })
        val shipmentId = requireNotNull(shipment.id)
        val loserLoaded = CountDownLatch(1)
        try {
            Executors.newSingleThreadExecutor().use { executor ->
                val loser = requireNotNull(transactions.execute {
                    orderRepository.lockById(fixture.orderId)
                    val result = executor.submit<Result<ShipmentDetails>> {
                        runCatching {
                            requireNotNull(transactions.execute {
                                assertEquals(
                                    ShipmentStatus.LABEL_CREATED,
                                    shipmentRepository.findByShipmentNo(shipment.shipmentNo)?.status,
                                )
                                loserLoaded.countDown()
                                if (dispatchFirst) {
                                    shipmentService.cancelShipment(shipment.shipmentNo, "cancel", fixture.adminId, "cancel")
                                } else {
                                    shipmentService.dispatchShipment(shipment.shipmentNo, "late note", fixture.adminId, "dispatch")
                                }
                            })
                        }
                    }
                    assertTrue(loserLoaded.await(5, SECONDS))
                    if (dispatchFirst) {
                        shipmentService.dispatchShipment(shipment.shipmentNo, "sent", fixture.adminId, "dispatch")
                    } else {
                        shipmentService.cancelShipment(shipment.shipmentNo, "cancel", fixture.adminId, "cancel")
                    }
                    result
                })
                assertIs<ShipmentStatusException>(loser.get(10, SECONDS).exceptionOrNull())
            }
            val persisted = shipmentRepository.findById(shipmentId).orElseThrow()
            assertEquals(if (dispatchFirst) ShipmentStatus.IN_TRANSIT else ShipmentStatus.CANCELLED, persisted.status)
            assertEquals(if (dispatchFirst) "sent" else null, persisted.note)
            assertEquals(if (dispatchFirst) OrderStatus.SHIPPED else OrderStatus.PAID, orderRepository.findStatusById(fixture.orderId))
            val item = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId).single()
            assertEquals(if (dispatchFirst) AllocationStatus.ALLOCATED else AllocationStatus.RELEASED, item.allocationStatus)
            assertEquals(if (dispatchFirst) null else "cancel", item.releaseReason)
            assertEquals(
                if (dispatchFirst) 1 else 0,
                outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("SHIPMENT", shipmentId, "SHIPMENT_DISPATCHED").size,
            )
            assertEquals(
                if (dispatchFirst) 0 else 1,
                outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("SHIPMENT", shipmentId, "SHIPMENT_CANCELLED").size,
            )
            val loserOperation = if (dispatchFirst) "CANCEL_SHIPMENT" else "DISPATCH_SHIPMENT"
            val loserKey = if (dispatchFirst) "cancel" else "dispatch"
            assertNull(logisticsIdempotencyRepository.findByActorIdAndOperationAndIdempotencyKey(fixture.adminId, loserOperation, loserKey))
            val winnerOperation = if (dispatchFirst) "DISPATCH_SHIPMENT" else "CANCEL_SHIPMENT"
            val winnerKey = if (dispatchFirst) "dispatch" else "cancel"
            assertNotNull(logisticsIdempotencyRepository.findByActorIdAndOperationAndIdempotencyKey(fixture.adminId, winnerOperation, winnerKey))
        } finally {
            transactions.executeWithoutResult {
                logisticsIdempotencyRepository.deleteAllByShipmentId(shipmentId)
                shipmentItemRepository.deleteAllByShipmentId(shipmentId)
                shipmentRepository.deleteAllByIdIn(listOf(shipmentId))
                outboxEventRepository.deleteAllByAggregateTypeAndAggregateIdIn("SHIPMENT", listOf(shipmentId))
                outboxEventRepository.deleteAllByAggregateTypeAndAggregateIdIn("ORDER", listOf(fixture.orderId))
                orderItemRepository.deleteAllByOrderId(fixture.orderId)
                orderRepository.deleteById(fixture.orderId)
                userRepository.deleteById(fixture.adminId)
            }
        }
    }

    @ParameterizedTest
    @CsvSource(
        "LABEL_PENDING, SHIPMENT_LABEL_REQUESTED, false",
        "CANCEL_PENDING, SHIPMENT_LABEL_REQUESTED, false",
        "CANCEL_PENDING, SHIPMENT_CANCEL_REQUESTED, true",
    )
    fun `replaying a pending shipment operation leaves its exhausted task for explicit recovery`(
        pendingStatus: ShipmentStatus,
        eventType: String,
        hasTrackingNumber: Boolean,
    ) {
        val fixture = createFixture("retry-$pendingStatus-$hasTrackingNumber")
        val carrier = mock(Carrier::class.java)
        `when`(carrier.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = false, polling = false))
        doReturn(carrier).`when`(carrierRegistry).find(CarrierCode.FOUR_PX)
        doReturn(carrier).`when`(carrierRegistry).require(CarrierCode.FOUR_PX)
        val create = {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.FOUR_PX, null, listOf(fixture.orderItemId), listOf(1),
                null, fixture.adminId, "create-cancel-retry",
            )
        }
        val shipment = create().shipment
        val shipmentId = requireNotNull(shipment.id)
        if (hasTrackingNumber) {
            shipmentRepository.markLabelCreated(
                shipmentId, ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED,
                "TRACK-CANCEL-RETRY", "TRACK-CANCEL-RETRY", null, null,
            )
        }
        val cancel = {
            shipmentService.cancelShipment(shipment.shipmentNo, "operator cancelled", fixture.adminId, "cancel-retry")
        }
        val replay = if (pendingStatus == ShipmentStatus.CANCEL_PENDING) cancel else create
        if (pendingStatus == ShipmentStatus.CANCEL_PENDING) cancel()
        val exhausted = requireNotNull(
            outboxEventRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "SHIPMENT", shipmentId, eventType,
            ),
        )
        exhausted.status = OutboxEvent.Status.NEEDS_REPLAY
        exhausted.attempts = 3
        exhausted.lastErrorCode = "CarrierException"
        outboxEventRepository.saveAndFlush(exhausted)

        repeat(2) {
            val pending = replay()
            assertEquals(shipmentId, pending.shipment.id)
            assertEquals(pendingStatus, pending.shipment.status)
            assertEquals(AllocationStatus.ALLOCATED, pending.items.single().allocationStatus)
        }

        val task = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("SHIPMENT", shipmentId, eventType).single()
        assertEquals(exhausted.id, task.id)
        assertEquals(OutboxEvent.Status.NEEDS_REPLAY, task.status)
        assertEquals(3, task.attempts)
        assertEquals("CarrierException", task.lastErrorCode)
    }

    @Test
    fun `shipment is logically deleted before it can be permanently deleted`() {
        val fixture = createFixture("delete-lifecycle")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-DELETE",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-delete",
        )
        val shipmentId = requireNotNull(created.shipment.id)
        val cancelled = shipmentService.cancelShipment(
            created.shipment.shipmentNo, "cancel before deletion", fixture.adminId, "cancel-delete",
        )
        shipmentTrackRepository.saveAndFlush(
            ShipmentTrack(
                shipment = cancelled.shipment,
                carrierEventId = "delete-track",
                statusCode = "IN_TRANSIT",
                normalizedStatus = NormalizedTrackingStatus.IN_TRANSIT,
                source = TrackSource.MANUAL,
                occurredAt = Instant.parse("2026-08-01T00:00:00Z"),
            ),
        )

        val deleted = shipmentService.deleteShipment(created.shipment.shipmentNo, fixture.adminId)

        assertEquals(ShipmentStatus.DELETED, deleted.status)
        assertEquals(
            AllocationStatus.RELEASED,
            shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId).single().allocationStatus,
        )
        assertEquals(
            "cancel before deletion",
            shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId).single().releaseReason,
        )
        assertEquals(emptyList(), shipmentService.listCustomer(fixture.orderNo, 100L))

        shipmentService.permanentlyDeleteShipment(created.shipment.shipmentNo, fixture.adminId)

        assertFalse(shipmentRepository.existsById(shipmentId))
        assertEquals(emptyList(), shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId))
        assertEquals(emptyList(), shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId))
        assertNull(
            logisticsIdempotencyRepository.findByActorIdAndOperationAndIdempotencyKey(
                fixture.adminId,
                "CREATE_SHIPMENT",
                "create-delete",
            ),
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `signed split shipments retain fulfillment even after a legacy deletion`(legacyDeleted: Boolean) {
        val fixture = createFixture(if (legacyDeleted) "legacy-signed" else "signed")
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        val secondItemId = requireNotNull(saveOrderItem(order, 20).id)
        val first = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-SPLIT-FIRST", listOf(fixture.orderItemId), listOf(1),
            null, fixture.adminId, "create-first",
        ).shipment
        val firstId = requireNotNull(first.id)
        val firstDispatched = shipmentService.dispatchShipment(first.shipmentNo, null, fixture.adminId, "dispatch-first").shipment
        val firstDeliveredAt = requireNotNull(firstDispatched.shippedAt).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)
        seedDelivery(firstId, firstDeliveredAt)
        if (legacyDeleted) {
            seedLegacyDeletion(firstId, firstDeliveredAt)
        }
        assertFailsWith<ShipmentStatusException> {
            shipmentService.deleteShipment(first.shipmentNo, fixture.adminId)
        }
        assertFailsWith<ShipmentStatusException> {
            shipmentService.permanentlyDeleteShipment(first.shipmentNo, fixture.adminId)
        }
        assertFailsWith<ShipmentAllocationConflictException> {
            shipmentService.createShipment(
                fixture.orderNo, CarrierCode.MANUAL, "TRACK-SPLIT-DUPLICATE", listOf(fixture.orderItemId), listOf(1),
                null, fixture.adminId, "duplicate",
            )
        }
        assertEquals(1L, shipmentItemRepository.countActiveAllocations(listOf(fixture.orderItemId)))
        assertEquals(
            1L,
            shipmentItemRepository.findActiveAllocations(listOf(fixture.orderItemId)).single().allocatedQuantity,
        )
        val firstItem = shipmentItemRepository.findAllByShipment_IdOrderById(firstId).single()
        assertEquals(if (legacyDeleted) AllocationStatus.RELEASED else AllocationStatus.ALLOCATED, firstItem.allocationStatus)

        shipmentService.reconcileOrderDelivery(fixture.orderId)
        assertEquals(OrderStatus.SHIPPED, orderRepository.findStatusById(fixture.orderId))
        assertEquals(listOf(fixture.orderId), orderRepository.findFulfillmentPendingIds(listOf(fixture.orderId)))
        assertTrue(shipmentService.shipmentOptions(fixture.orderNo, fixture.adminId).canCreate)
        val second = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-SPLIT-SECOND", listOf(secondItemId), listOf(1),
            null, fixture.adminId, "create-second",
        ).shipment
        shipmentService.dispatchShipment(second.shipmentNo, null, fixture.adminId, "dispatch-second")
        shipmentService.reconcileOrderDelivery(fixture.orderId)
        assertEquals(OrderStatus.SHIPPED, orderRepository.findStatusById(fixture.orderId))
        assertEquals(
            emptyList(),
            outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", fixture.orderId, "DELIVERED"),
        )
        val lastDeliveredAt = firstDeliveredAt.plusSeconds(60)
        seedDelivery(requireNotNull(second.id), lastDeliveredAt)
        shipmentService.reconcileOrderDelivery(fixture.orderId)
        shipmentService.reconcileOrderDelivery(fixture.orderId)
        assertEquals(OrderStatus.DELIVERED, orderRepository.findStatusById(fixture.orderId))
        assertEquals(lastDeliveredAt, orderRepository.findById(fixture.orderId).orElseThrow().deliveredAt)
        assertEquals(
            1,
            outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", fixture.orderId, "DELIVERED").size,
        )
        val shipmentHistory = shipmentRepository.lockAllByOrderId(fixture.orderId)
        assertEquals(listOf(firstDeliveredAt, lastDeliveredAt), shipmentHistory.map { it.deliveredAt })
        val historyItems = shipmentItemRepository.findAllByShipment_IdInOrderByShipment_IdAscIdAsc(
            shipmentHistory.map { requireNotNull(it.id) },
        )
        assertEquals(mapOf(fixture.orderItemId to 1, secondItemId to 1), historyItems.associate { it.orderItemId to it.quantity })
    }

    @Test
    fun `a delivered shipment with only part of an order line cannot deliver the order`() {
        val fixture = createFixture("partial-line", quantity = 2)
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-PARTIAL-LINE", listOf(fixture.orderItemId), listOf(2),
            null, fixture.adminId, "create-partial-line",
        ).shipment
        val shipmentId = requireNotNull(shipment.id)
        shipmentService.dispatchShipment(shipment.shipmentNo, null, fixture.adminId, "dispatch-partial-line")
        assertEquals(1, jdbcTemplate.update("UPDATE shipment_items SET quantity = 1 WHERE shipment_id = ?", shipmentId))
        seedDelivery(shipmentId, Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1))

        shipmentService.reconcileOrderDelivery(fixture.orderId)

        assertEquals(OrderStatus.SHIPPED, orderRepository.findStatusById(fixture.orderId))
        assertEquals(
            emptyList(),
            outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", fixture.orderId, "DELIVERED"),
        )
    }

    @Test
    fun `full Stripe chargeback keeps tracking and delivery on dispatched parcels and blocks dispatch`() {
        val fixture = createFixture("chargeback-shipment")
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        val secondItemId = requireNotNull(saveOrderItem(order, 20).id)
        val shipped = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-CHARGEBACK-SHIPPED", listOf(fixture.orderItemId), listOf(1),
            null, fixture.adminId, "create-shipped",
        ).shipment
        val unshipped = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-CHARGEBACK-UNSHIPPED", listOf(secondItemId), listOf(1),
            null, fixture.adminId, "create-unshipped",
        ).shipment
        val dispatched = shipmentService.dispatchShipment(
            shipped.shipmentNo, null, fixture.adminId, "dispatch-shipped",
        ).shipment
        val shipmentId = requireNotNull(dispatched.id)
        orderRepository.findById(fixture.orderId).orElseThrow().apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.CANCELLED
            cancelReason = STRIPE_CHARGEBACK_LOST
            orderRepository.saveAndFlush(this)
        }
        val tracking = TrackingEvent(
            trackingNo = requireNotNull(dispatched.trackingNo),
            carrierEventId = "chargeback-out-for-delivery",
            statusCode = "OUT_FOR_DELIVERY",
            normalizedStatus = NormalizedTrackingStatus.OUT_FOR_DELIVERY,
            location = null,
            description = null,
            occurredAt = requireNotNull(dispatched.shippedAt).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1),
            raw = null,
        )
        doAnswer { invocation ->
            val event = invocation.getArgument<TrackingEvent>(1)
            shipmentTrackRepository.saveAndFlush(
                ShipmentTrack(
                    shipment = shipmentRepository.getReferenceById(shipmentId),
                    carrierEventId = event.carrierEventId,
                    statusCode = event.statusCode,
                    normalizedStatus = event.normalizedStatus,
                    source = invocation.getArgument<TrackSource>(2),
                    occurredAt = event.occurredAt,
                ),
            )
            true
        }.`when`(shipmentTrackRepository).insertOnConflictDoNothing(
            eq(shipmentId), any(TrackingEvent::class.java) ?: tracking, any(TrackSource::class.java) ?: TrackSource.WEBHOOK,
        )

        shipmentService.handleTrackingEvent(CarrierCode.MANUAL, tracking, TrackSource.WEBHOOK)
        assertEquals(ShipmentStatus.OUT_FOR_DELIVERY, shipmentRepository.findById(shipmentId).orElseThrow().status)
        shipmentService.markManualDelivered(
            shipped.shipmentNo, tracking.occurredAt.plusSeconds(1), "parcel received", fixture.adminId, "sign-shipped",
        )

        assertEquals(ShipmentStatus.DELIVERED, shipmentRepository.findById(shipmentId).orElseThrow().status)
        assertEquals(
            listOf(NormalizedTrackingStatus.OUT_FOR_DELIVERY, NormalizedTrackingStatus.DELIVERED),
            shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId)
                .map { it.normalizedStatus },
        )
        val cancelledOrder = orderRepository.findById(fixture.orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, cancelledOrder.status)
        assertEquals(OrderPaymentStatus.CANCELLED, cancelledOrder.paymentStatus)
        assertEquals(STRIPE_CHARGEBACK_LOST, cancelledOrder.cancelReason)
        assertNull(cancelledOrder.deliveredAt)

        assertFailsWith<ShipmentStatusException> {
            shipmentService.dispatchShipment(unshipped.shipmentNo, null, fixture.adminId, "dispatch-unshipped")
        }
        assertEquals(
            ShipmentStatus.LABEL_CREATED,
            shipmentRepository.findById(requireNotNull(unshipped.id)).orElseThrow().status,
        )
    }

    @Test
    fun `full refund only restocks the unshipped parcel when a signed parcel was deleted by old code`() {
        val type = productTypeRepository.saveAndFlush(ProductType(code = "SHIP_REFUND", name = "Shipment refund"))
        val product = Product(productType = type, name = "Shipment refund product")
        val variants = listOf("Black", "White").map { color ->
            ProductVariant(
                sku = "SHIP-REFUND-$color",
                color = color,
                price = BigDecimal.TEN,
                warehouseVolume = 5,
                salesVolume = 1,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "color=$color",
            ).also(product::addVariant)
        }
        val productId = requireNotNull(productRepository.saveAndFlush(product).id)
        val (shippedVariantId, unshippedVariantId) = variants.map { requireNotNull(it.id) }
        val fixture = createFixture("refund-legacy", shippedVariantId, productId)
        val order = orderRepository.findById(fixture.orderId).orElseThrow()
        val unshippedItemId = requireNotNull(saveOrderItem(order, unshippedVariantId, productId).id)
        val shipped = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-REFUND-SHIPPED", listOf(fixture.orderItemId), listOf(1),
            null, fixture.adminId, "create-shipped",
        ).shipment
        val unshipped = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.MANUAL, "TRACK-REFUND-UNSHIPPED", listOf(unshippedItemId), listOf(1),
            null, fixture.adminId, "create-unshipped",
        ).shipment
        val dispatched = shipmentService.dispatchShipment(shipped.shipmentNo, null, fixture.adminId, "dispatch-shipped").shipment
        val deliveredAt = requireNotNull(dispatched.shippedAt).plusSeconds(1)
        val shippedId = requireNotNull(shipped.id)
        seedDelivery(shippedId, deliveredAt)
        seedLegacyDeletion(shippedId, deliveredAt)

        paymentInventory.applyFullRefund(requireNotNull(orderRepository.lockById(fixture.orderId)), wasCollected = true)

        assertEquals(5, variantRepository.findById(shippedVariantId).orElseThrow().warehouseVolume)
        assertEquals(6, variantRepository.findById(unshippedVariantId).orElseThrow().warehouseVolume)
        assertEquals(0L, variantRepository.findById(shippedVariantId).orElseThrow().salesVolume)
        assertEquals(0L, variantRepository.findById(unshippedVariantId).orElseThrow().salesVolume)
        assertEquals(ShipmentStatus.DELETED, shipmentRepository.findById(shippedId).orElseThrow().status)
        val unshippedId = requireNotNull(unshipped.id)
        assertEquals(ShipmentStatus.CANCELLED, shipmentRepository.findById(unshippedId).orElseThrow().status)
        assertEquals(
            PaymentInventoryService.REFUND_CANCEL_REASON,
            shipmentItemRepository.findAllByShipment_IdOrderById(unshippedId).single().releaseReason,
        )
    }

    @Test
    fun `logically deleted shipment rejects status changes including idempotent cancel replay`() {
        val fixture = createFixture("deleted-status-guard")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-DELETED-STATUS-GUARD",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-deleted-status-guard",
        )
        shipmentService.cancelShipment(
            shipmentNo = created.shipment.shipmentNo,
            reason = "cancel before deletion",
            adminId = fixture.adminId,
            idempotencyKey = "cancel-before-deletion",
        )
        shipmentService.deleteShipment(created.shipment.shipmentNo, fixture.adminId)
        shipmentService.handleTrackingEvent(
            CarrierCode.MANUAL,
            TrackingEvent(
                trackingNo = "TRACK-DELETED-STATUS-GUARD",
                carrierEventId = "deleted-status-guard-event",
                statusCode = "IN_TRANSIT",
                normalizedStatus = NormalizedTrackingStatus.IN_TRANSIT,
                location = "warehouse",
                description = "must be ignored",
                occurredAt = Instant.parse("2026-08-20T12:00:00Z"),
                raw = null,
            ),
            TrackSource.WEBHOOK,
        )

        val replayError = assertFailsWith<ShipmentStatusException> {
            shipmentService.cancelShipment(
                shipmentNo = created.shipment.shipmentNo,
                reason = "cancel before deletion",
                adminId = fixture.adminId,
                idempotencyKey = "cancel-before-deletion",
            )
        }
        assertEquals("已逻辑删除的运单不能再变更状态", replayError.message)
        assertFailsWith<ShipmentStatusException> {
            shipmentService.dispatchShipment(
                shipmentNo = created.shipment.shipmentNo,
                note = null,
                adminId = fixture.adminId,
                idempotencyKey = "dispatch-after-deletion",
            )
        }
        assertFailsWith<ShipmentStatusException> {
            shipmentService.markManualDelivered(
                shipmentNo = created.shipment.shipmentNo,
                occurredAt = null,
                reason = "deliver after deletion",
                adminId = fixture.adminId,
                idempotencyKey = "deliver-after-deletion",
            )
        }
        assertEquals(
            ShipmentStatus.DELETED,
            shipmentRepository.findById(requireNotNull(created.shipment.id)).get().status,
        )
        assertEquals(
            emptyList(),
            shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(
                requireNotNull(created.shipment.id),
            ),
        )
    }

    @Test
    fun `permanent shipment deletion rejects a shipment that is not logically deleted`() {
        val fixture = createFixture("delete-guard")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-DELETE-GUARD",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-delete-guard",
        )

        assertFailsWith<top.foxball.shopmall.handler.ShipmentStatusException> {
            shipmentService.deleteShipment(created.shipment.shipmentNo, fixture.adminId)
        }
        assertFailsWith<top.foxball.shopmall.handler.ShipmentStatusException> {
            shipmentService.permanentlyDeleteShipment(created.shipment.shipmentNo, fixture.adminId)
        }
        assertEquals(ShipmentStatus.LABEL_CREATED, shipmentRepository.findById(requireNotNull(created.shipment.id)).get().status)
    }

    @Test
    fun `admin shipment list handles absent and case-insensitive tracking number filters`() {
        val fixture = createFixture("admin-list")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-ADMIN-LIST",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-admin-list",
        )

        val unfiltered = shipmentService.listAdmin(fixture.adminId, AdminShipmentQuery(trackingNo = "   "))
        val filtered = shipmentService.listAdmin(
            fixture.adminId,
            AdminShipmentQuery(trackingNo = "track-admin"),
        )

        assertEquals(listOf(created.shipment.id), unfiltered.content.map { it.shipment.id })
        assertEquals(listOf(created.shipment.id), filtered.content.map { it.shipment.id })
    }

    @Test
    fun `admin error filter includes current exhausted label and void tasks and ignores recovered tasks`() {
        val fixture = createFixture("admin-async-errors")
        val adapter = mock(Carrier::class.java)
        `when`(adapter.capabilities).thenReturn(CarrierCapabilities(remoteLabel = true, webhook = false, polling = false))
        doReturn(adapter).`when`(carrierRegistry).find(CarrierCode.FOUR_PX)
        val shipment = shipmentService.createShipment(
            fixture.orderNo, CarrierCode.FOUR_PX, null, listOf(fixture.orderItemId), listOf(1),
            null, fixture.adminId, "create-admin-async-errors",
        ).shipment
        val shipmentId = requireNotNull(shipment.id)
        val labelType = "SHIPMENT_LABEL_REQUESTED"
        val labelTask = requireNotNull(
            outboxEventRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "SHIPMENT", shipmentId, labelType,
            ),
        )
        val errorQuery = AdminShipmentQuery(orderNo = fixture.orderNo, hasError = true)
        val okQuery = errorQuery.copy(hasError = false)
        val assertCurrentError = { expected: Boolean ->
            assertEquals(
                if (expected) listOf(shipmentId) else emptyList(),
                shipmentService.listAdmin(fixture.adminId, errorQuery).content.map { it.shipment.id },
            )
            assertEquals(
                if (expected) emptyList() else listOf(shipmentId),
                shipmentService.listAdmin(fixture.adminId, okQuery).content.map { it.shipment.id },
            )
        }

        labelTask.status = OutboxEvent.Status.DEAD
        outboxEventRepository.saveAndFlush(labelTask)
        assertCurrentError(true)
        val replacementTask = outboxEventRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = shipmentId, eventType = labelType,
                status = OutboxEvent.Status.SENT, lastErrorCode = "${OutboxDeliveryMarkers.LEASE_PREFIX}label-test",
            ),
        )
        assertCurrentError(false)

        val cancelled = shipmentRepository.findById(shipmentId).orElseThrow()
        cancelled.status = ShipmentStatus.CANCEL_PENDING
        cancelled.trackingNo = "CANCEL-TASK-NO"
        cancelled.trackingNoNormalized = "CANCEL-TASK-NO"
        shipmentRepository.saveAndFlush(cancelled)
        replacementTask.status = OutboxEvent.Status.DEAD
        replacementTask.lastErrorCode = "CarrierException"
        outboxEventRepository.saveAndFlush(replacementTask)
        assertCurrentError(false)
        val voidTask = outboxEventRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "SHIPMENT", aggregateId = shipmentId, eventType = "SHIPMENT_CANCEL_REQUESTED",
                status = OutboxEvent.Status.NEEDS_REPLAY,
            ),
        )
        assertCurrentError(true)

        voidTask.status = OutboxEvent.Status.ACKNOWLEDGED
        outboxEventRepository.saveAndFlush(voidTask)
        assertCurrentError(false)
        cancelled.lastTrackError = "tracking provider unavailable"
        shipmentRepository.saveAndFlush(cancelled)
        assertCurrentError(true)
    }

    @Test
    fun `customer cannot read another customers shipment`() {
        val fixture = createFixture("customer-ownership")
        val created = shipmentService.createShipment(
            orderNo = fixture.orderNo,
            carrierCode = CarrierCode.MANUAL,
            trackingNo = "TRACK-CUSTOMER-OWNERSHIP",
            orderItemIds = listOf(fixture.orderItemId),
            quantities = listOf(1),
            note = null,
            adminId = fixture.adminId,
            idempotencyKey = "create-customer-ownership",
        )

        assertFailsWith<ForbiddenException> {
            shipmentService.getCustomer(fixture.orderNo, created.shipment.shipmentNo, 101L)
        }
        val inaccessible = assertFailsWith<ShipmentNotFoundException> {
            shipmentService.trackByTrackingNumber(CarrierCode.MANUAL, "TRACK-CUSTOMER-OWNERSHIP", 101L)
        }
        val missing = assertFailsWith<ShipmentNotFoundException> {
            shipmentService.trackByTrackingNumber(CarrierCode.MANUAL, "TRACK-CUSTOMER-MISSING", 101L)
        }
        assertEquals(missing.message, inaccessible.message)
    }

    private fun stubTrackingInsert(shipmentId: Long) {
        val fallbackEvent = mock(TrackingEvent::class.java)
        doAnswer { invocation ->
            val event = invocation.getArgument<TrackingEvent>(1)
            shipmentTrackRepository.saveAndFlush(
                ShipmentTrack(
                    shipment = shipmentRepository.getReferenceById(shipmentId),
                    carrierEventId = event.carrierEventId,
                    statusCode = event.statusCode,
                    normalizedStatus = event.normalizedStatus,
                    source = invocation.getArgument<TrackSource>(2),
                    description = event.description,
                    occurredAt = event.occurredAt,
                ),
            )
            true
        }.`when`(shipmentTrackRepository).insertOnConflictDoNothing(
            eq(shipmentId), any(TrackingEvent::class.java) ?: fallbackEvent, eq(TrackSource.MANUAL) ?: TrackSource.MANUAL,
        )
    }

    private fun seedDelivery(shipmentId: Long, deliveredAt: Instant) {
        assertEquals(
            1,
            shipmentRepository.markDelivered(shipmentId, listOf(ShipmentStatus.IN_TRANSIT), ShipmentStatus.DELIVERED, deliveredAt),
        )
    }

    private fun seedLegacyDeletion(shipmentId: Long, deletedAt: Instant) {
        val shipment = shipmentRepository.findById(shipmentId).orElseThrow()
        shipment.status = ShipmentStatus.DELETED
        shipmentRepository.saveAndFlush(shipment)
        assertEquals(1, shipmentItemRepository.releaseAllocatedByShipmentId(shipmentId, deletedAt, "SHIPMENT_DELETED"))
    }

    private fun createFixture(
        suffix: String, variantId: Long = 10, productId: Long = 1, quantity: Int = 1, snapshot: String = "{}",
    ): Fixture {
        val admin = userRepository.saveAndFlush(
            User(
                email = "admin-$suffix@example.com",
                username = "admin-$suffix",
                password = "encoded-password",
                role = Role.ADMIN,
            ),
        )
        val order = orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = "ORDER-${suffix.uppercase()}",
                customerId = 100,
                status = OrderStatus.PAID,
                itemsSubtotal = BigDecimal.TEN,
                totalAmount = BigDecimal.TEN,
                shippingAddress = OrderShippingAddress(
                    name = "Test User",
                    phone = "+14155550123",
                    country = "US",
                    city = "Austin",
                    address1 = "1 Main St",
                ),
            ),
        )
        return Fixture(
            adminId = requireNotNull(admin.id),
            orderId = requireNotNull(order.id),
            orderNo = order.orderNo,
            orderItemId = requireNotNull(saveOrderItem(order, variantId, productId, quantity, snapshot).id),
        )
    }

    private fun saveOrderItem(
        order: OrderEntity, variantId: Long, productId: Long = 1, quantity: Int = 1, snapshot: String = "{}",
    ): OrderItem =
        orderItemRepository.saveAndFlush(
            OrderItem(
                order = order,
                productId = productId,
                variantId = variantId,
                sku = "SHIPMENT-TEST-$variantId",
                productSnapshot = snapshot,
                unitPrice = BigDecimal.TEN,
                quantity = quantity,
                lineTotal = BigDecimal.TEN.multiply(quantity.toBigDecimal()),
            ),
        )

    private data class Fixture(
        val adminId: Long,
        val orderId: Long,
        val orderNo: String,
        val orderItemId: Long,
    )
}
