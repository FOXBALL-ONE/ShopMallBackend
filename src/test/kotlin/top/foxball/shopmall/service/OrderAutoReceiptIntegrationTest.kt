package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.repository.FulfillmentQueryRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.SupportTicketMessageRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import top.foxball.shopmall.service.impl.OrderServiceImpl
import top.foxball.shopmall.service.impl.SupportTicketServiceImpl
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptPolicy
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSchedule
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptScheduleService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptScheduler
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSettingsUnavailableException
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptWaitingReason.AFTER_SALES
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptWaitingReason.DELIVERY
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.DAYS
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@MockitoBean(types = [
    OrderPaymentService::class, OrderIdempotencyService::class, OrderIdempotencyKeyService::class,
    OrderNoGenerator::class, ObjectMapper::class, UserService::class, CheckoutCancellationGuard::class, FileService::class,
])
@Import(
    OrderAutoReceiptIntegrationTest.Configuration::class,
    DomainEventPublisher::class,
    FulfillmentQueryRepository::class,
    OrderServiceImpl::class,
    SupportTicketServiceImpl::class,
    OrderAutoReceiptScheduleService::class,
)
class OrderAutoReceiptIntegrationTest @Autowired constructor(
    private val orders: OrderRepository,
    private val orderItems: OrderItemRepository,
    private val shipments: ShipmentRepository,
    private val shipmentItems: ShipmentItemRepository,
    private val tickets: SupportTicketRepository,
    private val messages: SupportTicketMessageRepository,
    private val outbox: OutboxEventRepository,
    private val manualReceipt: OrderService,
    private val ticketService: SupportTicketService,
    private val schedules: OrderAutoReceiptScheduleService,
    private val publisher: DomainEventPublisher,
    private val clock: Clock,
    private val entityManager: EntityManager,
    private val transactionManager: PlatformTransactionManager,
) {
    @MockitoBean
    private lateinit var settings: OrderAutoReceiptSettingsService

    @MockitoBean
    private lateinit var requestProtection: SupportTicketRequestProtection

    @MockitoBean
    private lateinit var access: AdminAccessService

    @MockitoSpyBean
    private lateinit var fulfillment: FulfillmentQueryRepository

    private val transactions = TransactionTemplate(transactionManager)
    private lateinit var scheduler: OrderAutoReceiptScheduler

    @BeforeEach
    fun setUp() {
        // Test data is cleared between methods, so each fixture starts with its own scan cursor.
        scheduler = OrderAutoReceiptScheduler(orders, settings, schedules, publisher, clock, transactionManager)
        doReturn(policies).`when`(settings).loadPolicies()
        `when`(access.requireTicketStaff(ADMIN, forUpdate = true)).thenReturn(User(id = ADMIN))
        `when`(requestProtection.normalizeIdempotencyKey(anyString())).thenAnswer { it.getArgument(0) }
        `when`(requestProtection.fingerprint(anyList(), anyList())).thenReturn("fingerprint")
        `when`(requestProtection.acquire(anyString(), anyLong(), anyString(), anyString(), anyBoolean()))
            .thenReturn(SupportTicketRequestProtection.Acquisition.Acquired(
                SupportTicketRequestProtection.Token("test", CUSTOMER, "key-hash", "fingerprint"),
            ))
    }

    @AfterEach
    fun clearFixture() {
        transactions.executeWithoutResult {
            messages.deleteAllInBatch()
            tickets.deleteAllInBatch()
            shipmentItems.deleteAllInBatch()
            shipments.deleteAllInBatch()
            orderItems.deleteAllInBatch()
            outbox.deleteAllInBatch()
            orders.deleteAllInBatch()
        }
    }

    @Test
    fun `policy boundaries use UTC creation time and archived and legacy orders stay outside the scan`() {
        val legacy = newOrder(firstEffective.minusNanos(1_000))
        val oldPolicy = newOrder(policyChanged.minusNanos(1_000))
        val due = newOrder(policyChanged)
        val tooEarly = newOrder(policyChanged.plusNanos(1_000))
        val archived = newOrder(policyChanged, status = OrderStatus.DELETED)

        assertNull(schedule(legacy))
        assertNull(schedule(archived))
        assertEquals(OrderAutoReceiptSchedule(utc(policyChanged.minusNanos(1_000)).plusDays(30), null), schedule(oldPolicy))
        assertEquals(OrderAutoReceiptSchedule(utc(now), null), schedule(due))
        assertEquals(utc(now.plusNanos(1_000)), schedule(tooEarly)?.earliestAt)

        `when`(settings.loadPolicies()).thenThrow(OrderAutoReceiptSettingsUnavailableException())
        assertNull(schedule(due))
        scheduler.scan()
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(due.id))

        doReturn(policies).`when`(settings).loadPolicies()
        repeat(2) { scheduler.scan() }
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(legacy.id))
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(oldPolicy.id))
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(tooEarly.id))
        assertEquals(OrderStatus.DELETED, orders.findStatusById(archived.id))
        assertCompletedOnce(due)
    }

    @Test
    fun `late split delivery can complete once all allocations have arrived and historic excess stays manual`() {
        val lateCreatedAt = now.minus(31, DAYS)
        val late = newOrder(lateCreatedAt, status = OrderStatus.SHIPPED, packageCount = 2, deliveredCount = 1)
        val incomplete = newOrder(policyChanged, packageCount = 2, deliveredCount = 1)
        val excess = newOrder(policyChanged, packageCount = 2, orderedQuantity = 1)
        assertEquals(DELIVERY, schedule(late)?.waitingReason)
        assertEquals(DELIVERY, schedule(incomplete)?.waitingReason)
        assertEquals(DELIVERY, schedule(excess)?.waitingReason)
        scheduler.scan()
        assertEquals(OrderStatus.SHIPPED, orders.findStatusById(late.id))
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(excess.id))

        transactions.executeWithoutResult {
            orders.lockById(late.id)!!.apply {
                status = OrderStatus.DELIVERED
                deliveredAt = now
            }
            shipments.findById(late.lastShipmentId).orElseThrow().apply {
                status = ShipmentStatus.DELIVERED
                deliveredAt = now
            }
        }
        assertEquals(OrderAutoReceiptSchedule(utc(lateCreatedAt).plusDays(30), null), schedule(late))
        scheduler.scan()
        assertCompletedOnce(late)
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(incomplete.id))
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(excess.id))
    }

    @Test
    fun `refund dispute and linked after sales hold completion until cleared`() {
        val refund = newOrder(policyChanged, paymentStatus = OrderPaymentStatus.REFUNDING)
        val dispute = newOrder(policyChanged)
        val afterSales = newOrder(policyChanged)
        val unrelatedTicket = newOrder(policyChanged)
        val disputeTask = outbox.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = dispute.id, eventType = PaymentDisputeCase.EVENT_TYPE,
                status = OutboxEvent.Status.NEEDS_REPLAY,
                payload = PaymentDisputeCase("dp_test", "needs_response", BigDecimal.TEN, "USD", null, null).encode(),
            ),
        )
        val ticket = newTicket(afterSales, SupportTicketStatus.IN_PROGRESS)
        newTicket(unrelatedTicket, SupportTicketStatus.OPEN, SupportServiceType.PRE_SALES)
        listOf(refund, dispute, afterSales).forEach { assertEquals(AFTER_SALES, schedule(it)?.waitingReason) }
        scheduler.scan()
        listOf(refund, dispute, afterSales).forEach { assertEquals(OrderStatus.DELIVERED, orders.findStatusById(it.id)) }
        assertCompletedOnce(unrelatedTicket)

        transactions.executeWithoutResult {
            orders.lockById(refund.id)!!.apply {
                paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
                refundedAmount = BigDecimal.ONE
            }
            orders.lockById(dispute.id)
            disputeTask.status = OutboxEvent.Status.ACKNOWLEDGED
            disputeTask.payload = PaymentDisputeCase("dp_test", "won", BigDecimal.TEN, "USD", null, null).encode()
            outbox.saveAndFlush(disputeTask)
            tickets.findById(requireNotNull(ticket.id)).orElseThrow().status = SupportTicketStatus.RESOLVED
        }
        listOf(refund, dispute, afterSales).forEach { assertNull(assertNotNull(schedule(it)).waitingReason) }
        scheduler.scan()
        listOf(refund, dispute, afterSales).forEach(::assertCompletedOnce)
    }

    @Test
    fun `candidate pages revisit an earlier hold after processing newer orders`() {
        val held = newOrder(policyChanged)
        val ticket = newTicket(held, SupportTicketStatus.OPEN)
        repeat(49) { newOrder(policyChanged, packageCount = 0) }
        val nextPage = newOrder(policyChanged)

        scheduler.scan()
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(nextPage.id))
        ticket.status = SupportTicketStatus.RESOLVED
        tickets.saveAndFlush(ticket)
        scheduler.scan()
        assertCompletedOnce(nextPage)
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(held.id))
        scheduler.scan()
        assertCompletedOnce(held)
    }

    @Test
    fun `concurrent scheduled and manual completion commit one completion outbox event`() {
        val order = newOrder(policyChanged)
        val locked = CountDownLatch(1)
        val allowScheduledCommit = CountDownLatch(1)
        doAnswer {
            // The real summary is invoked from the scheduled transaction after it takes the order row lock.
            locked.countDown()
            assertTrue(allowScheduledCommit.await(8, SECONDS))
            it.callRealMethod()
        }.`when`(fulfillment).summarize(order.id)

        Executors.newFixedThreadPool(2).use { pool ->
            val scheduled = pool.submit { scheduler.scan() }
            try {
                assertTrue(locked.await(5, SECONDS))
                val started = CountDownLatch(1)
                val manual = pool.submit<OrderStatus> {
                    started.countDown()
                    manualReceipt.complete(CUSTOMER, order.number).status
                }
                assertTrue(started.await(5, SECONDS))
                assertFailsWith<TimeoutException> { manual.get(200, MILLISECONDS) }
                allowScheduledCommit.countDown()
                scheduled.get(5, SECONDS)
                assertEquals(OrderStatus.COMPLETED, manual.get(5, SECONDS))
            } finally {
                allowScheduledCommit.countDown()
            }
        }
        scheduler.scan()
        assertCompletedOnce(order)
    }

    @ParameterizedTest
    @EnumSource(TicketAction::class)
    fun `scheduled receipt waits for the committed after sales change`(action: TicketAction) {
        val order = newOrder(policyChanged)
        val resolved = if (action == TicketAction.CREATE) null else newTicket(order, SupportTicketStatus.RESOLVED)
        val ticketWritten = CountDownLatch(1)
        val allowTicketCommit = CountDownLatch(1)
        val scanStarted = CountDownLatch(1)
        `when`(settings.loadPolicies()).thenAnswer {
            scanStarted.countDown()
            policies
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val ticketWrite = pool.submit {
                transactions.executeWithoutResult {
                    when (action) {
                        TicketAction.CREATE -> ticketService.create(
                            CUSTOMER,
                            CreateSupportTicketCommand(SupportServiceType.AFTER_SALES, orderNo = order.number,
                                subject = "Delivery help", content = "Please investigate.", idempotencyKey = "create-key"),
                        )
                        TicketAction.CUSTOMER_REOPEN -> ticketService.sendCustomerMessage(
                            CUSTOMER, requireNotNull(requireNotNull(resolved).id),
                            SendSupportTicketMessageCommand("Still unresolved", idempotencyKey = "message-key"),
                        )
                        TicketAction.ADMIN_REOPEN -> requireNotNull(resolved).let {
                            ticketService.updateByAdmin(
                                ADMIN, requireNotNull(it.id),
                                UpdateSupportTicketCommand(status = SupportTicketStatus.IN_PROGRESS,
                                    version = requireNotNull(it.version), idempotencyKey = "admin-key"),
                            )
                        }
                    }
                    ticketWritten.countDown()
                    assertTrue(allowTicketCommit.await(8, SECONDS))
                }
            }
            try {
                assertTrue(ticketWritten.await(5, SECONDS))
                val scheduled = pool.submit { scheduler.scan() }
                assertTrue(scanStarted.await(5, SECONDS))
                assertFailsWith<TimeoutException> { scheduled.get(200, MILLISECONDS) }
                allowTicketCommit.countDown()
                ticketWrite.get(5, SECONDS)
                scheduled.get(5, SECONDS)
            } finally {
                allowTicketCommit.countDown()
            }
        }
        assertEquals(AFTER_SALES, schedule(order)?.waitingReason)
        assertEquals(OrderStatus.DELIVERED, orders.findStatusById(order.id))
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", order.id, "COMPLETED").isEmpty())
    }

    enum class TicketAction { CREATE, CUSTOMER_REOPEN, ADMIN_REOPEN }

    private fun schedule(order: Fixture): OrderAutoReceiptSchedule? =
        schedules.scheduleFor(orders.findById(order.id).orElseThrow())

    private fun assertCompletedOnce(order: Fixture) {
        assertEquals(OrderStatus.COMPLETED, orders.findStatusById(order.id), "Order ${order.id}")
        val event = outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", order.id, "COMPLETED").single()
        assertEquals("""{"orderId":${order.id}}""", event.payload)
    }

    private fun newTicket(
        order: Fixture, status: SupportTicketStatus, type: SupportServiceType = SupportServiceType.AFTER_SALES,
    ): SupportTicket = tickets.saveAndFlush(
        SupportTicket(
            customerId = CUSTOMER, serviceType = type, status = status, subject = "Delivery help",
            content = "Please investigate.", order = orders.findById(order.id).orElseThrow(),
        ),
    )

    private fun newOrder(
        createdAt: Instant,
        status: OrderStatus = OrderStatus.DELIVERED,
        paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PAID,
        packageCount: Int = 1,
        deliveredCount: Int = packageCount,
        orderedQuantity: Int = maxOf(packageCount, 1),
    ): Fixture = assertNotNull(transactions.execute {
        val order = orders.saveAndFlush(
            OrderEntity(
                orderNo = UUID.randomUUID().toString().replace("-", ""),
                customerId = CUSTOMER, status = status, paymentStatus = paymentStatus, paidAt = createdAt,
                deletedPreviousStatus = OrderStatus.DELIVERED.takeIf { status == OrderStatus.DELETED },
                deliveredAt = now.takeIf { status != OrderStatus.SHIPPED }, totalAmount = BigDecimal.TEN,
                shippingAddress = OrderShippingAddress(
                    name = "Customer", phone = "+12025550100", country = "US", city = "Austin", address1 = "Test address",
                ),
            ),
        )
        val orderId = requireNotNull(order.id)
        entityManager.createQuery("update OrderEntity o set o.createdAt = :createdAt where o.id = :id")
            .setParameter("createdAt", createdAt)
            .setParameter("id", orderId)
            .executeUpdate()
        val item = orderItems.saveAndFlush(
            OrderItem(order = order, productId = 1, variantId = 1, sku = "SKU", productSnapshot = "{}", quantity = orderedQuantity),
        )
        var lastShipmentId = 0L
        repeat(packageCount) { index ->
            val delivered = index < deliveredCount
            val shipment = shipments.saveAndFlush(
                Shipment(
                    shipmentNo = UUID.randomUUID().toString().replace("-", ""),
                    orderId = orderId, createdBy = ADMIN,
                    status = if (delivered) ShipmentStatus.DELIVERED else ShipmentStatus.IN_TRANSIT,
                    shippingAddress = order.shippingAddress.copySnapshot(),
                    shippedAt = now.minusSeconds(60), deliveredAt = now.takeIf { delivered },
                ),
            )
            lastShipmentId = requireNotNull(shipment.id)
            shipmentItems.saveAndFlush(ShipmentItem(shipment = shipment, orderItemId = requireNotNull(item.id)))
        }
        Fixture(orderId, order.orderNo, lastShipmentId)
    })

    private data class Fixture(val id: Long, val number: String, val lastShipmentId: Long)

    @TestConfiguration
    @EnableConfigurationProperties(OrderProperties::class)
    class Configuration {
        @Bean
        fun clock(): Clock = Clock.fixed(now, ZoneOffset.ofHours(8))
    }

    private companion object {
        const val CUSTOMER = 7L
        const val ADMIN = 99L
        val now: Instant = Instant.parse("2026-12-03T02:00:00Z")
        val firstEffective: Instant = now.minus(90, DAYS)
        val policyChanged: Instant = now.minus(10, DAYS)
        val policies = listOf(OrderAutoReceiptPolicy(utc(firstEffective), 30), OrderAutoReceiptPolicy(utc(policyChanged), 10))
        fun utc(value: Instant): LocalDateTime = LocalDateTime.ofInstant(value, ZoneOffset.UTC)
    }
}
