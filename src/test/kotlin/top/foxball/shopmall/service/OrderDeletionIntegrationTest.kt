package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.transaction.TestTransaction
import org.springframework.transaction.annotation.Transactional
import jakarta.persistence.EntityManager
import top.foxball.shopmall.entity.jdbc.AllocationStatus
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketPriority
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.entity.jdbc.hasRefundHistory
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.logging.LogRetentionService
import top.foxball.shopmall.logging.RuntimeLoggingManager
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AnnouncementLifecycleScheduler
import top.foxball.shopmall.service.impl.HomeRecommendationLifecycleScheduler
import top.foxball.shopmall.service.impl.OrderDeliveryReconciliationScheduler
import top.foxball.shopmall.service.impl.OrderEventConsumer
import top.foxball.shopmall.service.impl.OrderTimeoutScheduler
import top.foxball.shopmall.service.impl.OutboxRelayScheduler
import top.foxball.shopmall.service.impl.ShipmentMaintenanceScheduler
import top.foxball.shopmall.service.impl.ShipmentTrackingScheduler
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.stripe.StripeRefundDetails
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@ActiveProfiles("test")
@MockitoBean(
    types = [
        RuntimeLoggingManager::class,
        LogRetentionService::class,
        OrderEventConsumer::class,
        OutboxRelayScheduler::class,
        OrderTimeoutScheduler::class,
        OrderDeliveryReconciliationScheduler::class,
        ShipmentTrackingScheduler::class,
        ShipmentMaintenanceScheduler::class,
        AnnouncementLifecycleScheduler::class,
        HomeRecommendationLifecycleScheduler::class,
    ],
)
@MockitoBean(name = "redisMessageListenerContainer", types = [RedisMessageListenerContainer::class])
@MockitoBean(name = "loggingSettingsMessageListenerContainer", types = [RedisMessageListenerContainer::class])
class OrderDeletionIntegrationTest {
    @Autowired
    private lateinit var orderService: OrderService

    @Autowired
    private lateinit var payments: OrderPaymentService

    @Autowired
    private lateinit var supportTickets: SupportTicketService

    @MockitoBean
    private lateinit var supportProtection: SupportTicketRequestProtection

    @MockitoBean
    private lateinit var checkoutGuard: top.foxball.shopmall.service.impl.CheckoutCancellationGuard

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Autowired
    private lateinit var paymentTaskService: PaymentTaskService

    @Autowired
    private lateinit var paymentTaskReplayAuditRepository: PaymentTaskReplayAuditRepository

    @Autowired
    private lateinit var shipmentService: ShipmentService

    @Autowired
    private lateinit var shipmentRepository: ShipmentRepository

    @Autowired
    private lateinit var shipmentItemRepository: ShipmentItemRepository

    @Autowired
    private lateinit var supportTicketRepository: SupportTicketRepository

    @MockitoBean
    private lateinit var stripeService: StripeService

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["COMPLETED", "REFUNDED"])
    @Transactional
    fun `completed order history survives archiving while unfulfilled refunded orders retain deletion behavior`(
        previousStatus: OrderStatus,
    ) {
        val admin = userRepository.saveAndFlush(
            User(
                email = "order-delete-admin@example.com",
                username = "order-delete-admin",
                password = "encoded-password",
                role = Role.ADMIN,
            ),
        )
        val order = orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = "ORDER-DELETE-INTEGRATION",
                customerId = 7001,
                status = previousStatus,
                paymentStatus = if (previousStatus == OrderStatus.COMPLETED) {
                    OrderPaymentStatus.PAID
                } else OrderPaymentStatus.REFUNDED,
                itemsSubtotal = BigDecimal("39.90"),
                totalAmount = BigDecimal("39.90"),
                shippingAddress = OrderShippingAddress(
                    name = "Delete Test",
                    phone = "+14155550123",
                    country = "US",
                    city = "Austin",
                    address1 = "1 Main St",
                ),
            ),
        )
        val item = orderItemRepository.saveAndFlush(
            OrderItem(
                order = order,
                productId = 8001,
                variantId = 80_001,
                sku = "DELETE-TEST-SKU",
                productSnapshot = "{}",
                unitPrice = BigDecimal("39.90"),
                quantity = 1,
                lineTotal = BigDecimal("39.90"),
            ),
        )
        val orderId = requireNotNull(order.id)
        val itemId = requireNotNull(item.id)

        val adminId = requireNotNull(admin.id)
        val before = orderService.getAdmin(adminId, order.orderNo).capabilities
        assertTrue(before.canDelete)
        assertFalse(before.canPermanentlyDelete)
        assertNull(before.deletionBlockReason)
        orderService.delete(adminId, order.orderNo)
        entityManager.flush()
        entityManager.clear()

        val deleted = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.DELETED, deleted.status)
        assertEquals(previousStatus, deleted.deletedPreviousStatus)
        assertEquals(deleted.createdAt, orderRepository.findLatestCreationTime(order.customerId))

        val after = orderService.getAdmin(adminId, order.orderNo).capabilities
        assertFalse(after.canDelete)
        if (previousStatus == OrderStatus.COMPLETED) {
            assertEquals(OrderStatus.COMPLETED, orderService.getCustomer(order.customerId, order.orderNo).order.customerFacingStatus)
            assertEquals(listOf(orderId), orderService.listCustomer(order.customerId, OrderPageQuery()).content.map { it.order.id })
            assertFalse(after.canPermanentlyDelete)
            assertEquals(
                after.deletionBlockReason,
                assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }.message,
            )
            assertTrue(orderRepository.existsById(orderId))
            assertTrue(orderItemRepository.existsById(itemId))
        } else {
            assertNull(orderRepository.findByOrderNoAndCustomerId(order.orderNo, order.customerId))
            assertTrue(after.canPermanentlyDelete)
            assertNull(after.deletionBlockReason)
            orderService.permanentlyDelete(adminId, order.orderNo)
            assertFalse(orderRepository.existsById(orderId))
            assertFalse(orderItemRepository.existsById(itemId))
        }
    }

    @Test
    @Transactional
    fun `customer status filters apply before paging and use the visible status of archived orders`() {
        val pending = saveOrder("HISTORY-PENDING", OrderStatus.PENDING_PAYMENT).also {
            it.paymentStatus = OrderPaymentStatus.PENDING_PAYMENT
            it.expiresAt = Instant.EPOCH
        }
        val paid = saveOrder("HISTORY-PAID", OrderStatus.PAID)
        val archived = saveOrder("HISTORY-ARCHIVED", OrderStatus.DELETED, OrderStatus.COMPLETED)
        val hidden = saveOrder("HISTORY-HIDDEN", OrderStatus.DELETED, OrderStatus.SHIPPED)
        saveOrder("HISTORY-CANCELLED", OrderStatus.CANCELLED)
        saveOrder("HISTORY-REFUNDED", OrderStatus.REFUNDED)
        saveOrder("HISTORY-OTHER-CUSTOMER", OrderStatus.PAID, customerId = pending.customerId + 1)

        val statuses = setOf(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID)
        val first = orderService.listCustomer(pending.customerId, OrderPageQuery(0, 1, statuses))
        val second = orderService.listCustomer(pending.customerId, OrderPageQuery(1, 1, statuses))
        val beyond = orderService.listCustomer(pending.customerId, OrderPageQuery(2, 1, statuses))
        assertEquals(2, first.totalPages)
        assertEquals(2L, second.totalElements)
        assertEquals(paid.orderNo, first.content.single().order.orderNo)
        assertEquals(pending.orderNo, second.content.single().order.orderNo)
        assertEquals(OrderStatus.PENDING_PAYMENT, second.content.single().order.customerFacingStatus)
        assertEquals(Instant.EPOCH, second.content.single().order.expiresAt)
        assertTrue(beyond.isEmpty)
        assertEquals(2L, beyond.totalElements)
        assertEquals(2, beyond.totalPages)
        assertEquals(
            archived.orderNo,
            orderService.listCustomer(pending.customerId, OrderPageQuery(statuses = setOf(OrderStatus.COMPLETED)))
                .content.single().order.orderNo,
        )
        val defaultNumbers = orderService.listCustomer(pending.customerId, OrderPageQuery()).content.map { it.order.orderNo }
        assertTrue(archived.orderNo in defaultNumbers)
        assertFalse(hidden.orderNo in defaultNumbers)
        assertEquals(5, defaultNumbers.size)
    }

    @ParameterizedTest
    @CsvSource("archive-first", "refund-first", "legacy-completed", "legacy-delivery-only")
    @Transactional
    fun `full refund archives retain owner order shipment refund and support history`(history: String) {
        val suffix = history.takeLast(12)
        val adminId = saveAdmin("archive-refund-$suffix")
        val owner = userRepository.saveAndFlush(User(
            username = "archive-owner-$suffix", email = "archive-owner-$suffix@example.invalid",
            password = "fixture", role = Role.CUSTOMER,
        )).id!!
        val other = userRepository.saveAndFlush(User(
            username = "archive-other-$suffix", email = "archive-other-$suffix@example.invalid",
            password = "fixture", role = Role.CUSTOMER,
        )).id!!
        val intent = "pi_archive_refund_$suffix"
        val order = saveOrder("ARCHIVE-FULL-REFUND-$suffix", OrderStatus.COMPLETED, customerId = owner).apply {
            paymentIntentId = intent
            deliveredAt = Instant.parse("2026-11-01T00:00:00Z")
        }
        val shipment = saveShipment(order, saveItem(order), "ARCHIVE-PARCEL-$suffix", ShipmentStatus.DELIVERED, shipped = true)
        val hidden = saveOrder("ARCHIVE-UNFULFILLED-$suffix", OrderStatus.DELETED, OrderStatus.REFUNDED, customerId = owner)
        hidden.paymentStatus = OrderPaymentStatus.REFUNDED
        val refund = PaymentRefund("re_archive_refund_$suffix", intent, PaymentAmount(order.totalAmount, "USD"), PaymentRefundStatus.SUCCEEDED)
        `when`(stripeService.listPaymentRefunds(intent)).thenReturn(listOf(StripeRefundDetails(refund, null)))
        val id = requireNotNull(order.id)
        val legacy = history.startsWith("legacy")
        if (legacy) {
            order.status = OrderStatus.DELETED
            order.deletedPreviousStatus = OrderStatus.REFUNDED
            order.refundPreviousStatus = OrderStatus.COMPLETED.takeIf { history == "legacy-completed" }
            order.paymentStatus = OrderPaymentStatus.REFUNDED
            order.refundedAmount = order.totalAmount
        }
        // The payment entry points suspend the caller's transaction before querying Stripe.
        TestTransaction.flagForCommit()
        TestTransaction.end()

        try {
            if (!legacy) {
                if (history == "archive-first") orderService.delete(adminId, order.orderNo)
                payments.reconcilePayment(id)
                val reconciled = orderRepository.findById(id).orElseThrow()
                assertEquals(OrderPaymentStatus.REFUNDED, reconciled.paymentStatus)
                assertEquals(refund.providerRefundId, reconciled.stripeRefundId)
                assertEquals(order.totalAmount, reconciled.refundedAmount)
                if (history == "refund-first") {
                    assertEquals(OrderStatus.REFUNDED, reconciled.status)
                    assertEquals(OrderStatus.COMPLETED, reconciled.refundPreviousStatus)
                    orderService.delete(adminId, order.orderNo)
                }
            }

            val expected = if (history == "legacy-delivery-only") OrderStatus.REFUNDED else OrderStatus.COMPLETED
            assertEquals(OrderStatus.DELETED, orderRepository.findById(id).orElseThrow().status)
            assertEquals(expected, orderService.getCustomer(owner, order.orderNo).order.customerFacingStatus)
            assertEquals(expected, orderService.getPayment(owner, order.orderNo).status)
            assertEquals(id, orderService.listCustomer(owner, OrderPageQuery(size = 1, statuses = setOf(expected))).content.single().order.id)
            assertTrue(orderService.listCustomer(owner, OrderPageQuery(statuses = setOf(OrderStatus.DELETED))).isEmpty)
            assertTrue(orderService.listCustomer(other, OrderPageQuery()).isEmpty)
            assertEquals(shipment.shipmentNo, shipmentService.listCustomer(order.orderNo, owner).single().shipment.shipmentNo)
            assertEquals(shipment.shipmentNo, shipmentService.getCustomer(order.orderNo, shipment.shipmentNo, owner).shipment.shipmentNo)
            val status = orderService.queryCustomerRefund(owner, order.orderNo)
            assertEquals(expected, status.orderStatus)
            assertEquals(refund.providerRefundId, status.refunds.single().stripeRefundId)
            assertEquals(OrderPaymentStatus.REFUNDED, status.paymentStatus)
            assertFalse(orderService.getAdmin(adminId, order.orderNo).capabilities.canPermanentlyDelete)
            assertTrue(orderService.getAdmin(adminId, hidden.orderNo).capabilities.canPermanentlyDelete)
            assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }
            assertFailsWith<OrderNotFoundException> { shipmentService.listCustomer(order.orderNo, other) }
            assertFailsWith<OrderNotFoundException> { shipmentService.getCustomer(order.orderNo, shipment.shipmentNo, other) }
            assertFailsWith<OrderNotFoundException> { orderService.getCustomer(other, order.orderNo) }
            assertFailsWith<OrderNotFoundException> { orderService.queryCustomerRefund(other, order.orderNo) }
            assertFailsWith<OrderNotFoundException> { orderService.getCustomer(owner, hidden.orderNo) }
            assertFailsWith<OrderNotFoundException> { shipmentService.listCustomer(hidden.orderNo, owner) }
            assertFailsWith<OrderNotFoundException> { orderService.queryCustomerRefund(owner, hidden.orderNo) }

            for ((actor, orderNo) in listOf(owner to order.orderNo, other to order.orderNo, owner to hidden.orderNo)) {
                val command = CreateSupportTicketCommand(
                    SupportServiceType.AFTER_SALES, orderNo = orderNo, subject = "Archived order help",
                    content = "Please check the order history", idempotencyKey = "archive-$actor-$orderNo",
                )
                val key = command.idempotencyKey
                `when`(supportProtection.normalizeIdempotencyKey(key)).thenReturn(key)
                `when`(supportProtection.fingerprint(
                    listOf(SupportServiceType.AFTER_SALES.name, SupportTicketPriority.LOW.name, orderNo, command.subject, command.content),
                )).thenReturn(key)
                `when`(supportProtection.acquire("create", actor, key, key, false)).thenReturn(
                    SupportTicketRequestProtection.Acquisition.Acquired(SupportTicketRequestProtection.Token("create", actor, key, key)),
                )
                if (actor == owner) {
                    assertEquals(orderNo, supportTickets.create(actor, command).orderNo)
                } else {
                    assertFailsWith<ForbiddenException> { supportTickets.create(actor, command) }
                }
            }
            assertFalse(orderService.getAdmin(adminId, hidden.orderNo).capabilities.canPermanentlyDelete)
        } finally {
            TestTransaction.start()
            val orderIds = listOf(id, requireNotNull(hidden.id))
            val ticketIds = supportTicketRepository.findIdsByOrderIdIn(orderIds)
            if (ticketIds.isNotEmpty()) supportTicketRepository.deleteAllByIdIn(ticketIds)
            val shipmentId = requireNotNull(shipment.id)
            shipmentItemRepository.deleteAllByShipmentId(shipmentId)
            shipmentRepository.deleteAllByIdIn(listOf(shipmentId))
            orderItemRepository.deleteAllByOrderIdIn(orderIds)
            outboxEventRepository.deleteAllByAggregateTypeAndAggregateIdIn("ORDER", orderIds)
            orderRepository.deleteAllByIdIn(orderIds)
            userRepository.deleteAllById(listOf(adminId, owner, other))
            TestTransaction.flagForCommit()
            TestTransaction.end()
        }
    }

    @Test
    @Transactional
    fun `owner can confirm an archived legacy delivery and still see its shipment`() {
        val adminId = saveAdmin("legacy-delivery")
        val current = saveOrder("DELIVERY-LIVE", OrderStatus.DELIVERED)
        val legacy = saveOrder("DELIVERY-LEGACY", OrderStatus.DELETED, OrderStatus.DELIVERED)
        val parcel = saveShipment(legacy, saveItem(legacy), "DELIVERY-PARCEL", ShipmentStatus.DELIVERED, shipped = true)
        val capabilities = orderService.getAdmin(adminId, current.orderNo).capabilities
        assertFalse(capabilities.canDelete)
        assertFalse(capabilities.canPermanentlyDelete)
        assertEquals(
            capabilities.deletionBlockReason,
            assertFailsWith<OrderStatusException> { orderService.delete(adminId, current.orderNo) }.message,
        )
        assertEquals(OrderStatus.DELIVERED, orderService.getCustomer(legacy.customerId, legacy.orderNo).order.customerFacingStatus)
        assertEquals(OrderStatus.DELIVERED, orderService.getPayment(legacy.customerId, legacy.orderNo).status)
        assertFailsWith<OrderNotFoundException> { orderService.getCustomer(legacy.customerId + 1, legacy.orderNo) }
        assertFailsWith<OrderNotFoundException> { orderService.complete(legacy.customerId + 1, legacy.orderNo) }
        assertFailsWith<OrderNotFoundException> { shipmentService.listCustomer(legacy.orderNo, legacy.customerId + 1) }
        assertFailsWith<OrderNotFoundException> { orderService.refundCustomer(legacy.customerId, legacy.orderNo, null) }
        assertFailsWith<OrderNotFoundException> { orderService.saveShippingAddressAsDefault(legacy.customerId, legacy.orderNo) }
        assertEquals(parcel.shipmentNo, shipmentService.listCustomer(legacy.orderNo, legacy.customerId).single().shipment.shipmentNo)

        assertEquals(OrderStatus.COMPLETED, orderService.complete(legacy.customerId, legacy.orderNo).customerFacingStatus)
        entityManager.flush()
        entityManager.clear()
        val completed = orderService.complete(legacy.customerId, legacy.orderNo)
        assertEquals(OrderStatus.DELETED, completed.status)
        assertEquals(OrderStatus.COMPLETED, completed.deletedPreviousStatus)
        assertEquals(parcel.shipmentNo, shipmentService.getCustomer(legacy.orderNo, parcel.shipmentNo, legacy.customerId).shipment.shipmentNo)
        assertFalse(orderService.getAdmin(adminId, legacy.orderNo).capabilities.canPermanentlyDelete)
    }

    @Test
    @Transactional
    fun `refund in progress blocks confirmation for both current and archived deliveries`() {
        val current = saveOrder("DELIVERY-REFUNDING", OrderStatus.REFUNDING).also {
            it.refundPreviousStatus = OrderStatus.DELIVERED
            it.paymentStatus = OrderPaymentStatus.REFUNDING
        }
        val legacy = saveOrder("DELIVERY-ARCHIVE-REFUNDING", OrderStatus.DELETED, OrderStatus.DELIVERED).also {
            it.paymentStatus = OrderPaymentStatus.REFUNDING
        }
        orderRepository.flush()

        val currentError = assertFailsWith<OrderStatusException> { orderService.complete(current.customerId, current.orderNo) }
        val legacyError = assertFailsWith<OrderStatusException> { orderService.complete(legacy.customerId, legacy.orderNo) }
        assertEquals(currentError.message, legacyError.message)
        entityManager.clear()
        val unchanged = orderRepository.findByOrderNo(legacy.orderNo)
        assertEquals(OrderStatus.DELETED, unchanged?.status)
        assertEquals(OrderStatus.DELIVERED, unchanged?.deletedPreviousStatus)
    }

    @Test
    @Transactional
    fun `fulfillment queue pages by per-line shipped quantities across split parcels`() {
        val adminId = saveAdmin("fulfillment-queue")
        val initialPendingCount = orderRepository.countFulfillmentPending()
        val paid = saveOrder("FULFILL-PAID", OrderStatus.PAID)
        saveItem(paid)
        val partial = saveOrder("FULFILL-PARTIAL", OrderStatus.SHIPPED)
        val pendingLine = saveItem(partial, quantity = 2)
        val dispatched = saveShipment(partial, pendingLine, "FULFILL-FIRST", ShipmentStatus.IN_TRANSIT)
        saveShipment(partial, pendingLine, "FULFILL-LABEL", ShipmentStatus.LABEL_CREATED)
        saveShipment(partial, pendingLine, "FULFILL-CANCELLED", ShipmentStatus.CANCELLED, shipped = true)
        saveShipment(partial, pendingLine, "FULFILL-DELETED-LABEL", ShipmentStatus.DELETED)
        val fullyShipped = saveOrder("FULFILL-ALL", OrderStatus.SHIPPED)
        val fullLine = saveItem(fullyShipped, quantity = 2)
        saveShipment(fullyShipped, fullLine, "FULFILL-DELIVERED", ShipmentStatus.DELIVERED)
        saveShipment(fullyShipped, fullLine, "FULFILL-OLD-SHIPPED", ShipmentStatus.DELETED, shipped = true)
        val archived = saveOrder("FULFILL-ARCHIVED", OrderStatus.DELETED, OrderStatus.DELIVERED)
        saveItem(archived)

        val query = AdminOrderQuery(size = 1, customerId = paid.customerId, fulfillmentPending = true)
        val first = orderService.listAdmin(adminId, query)
        val second = orderService.listAdmin(adminId, query.copy(page = 1))
        val beyond = orderService.listAdmin(adminId, query.copy(page = 2))
        assertEquals(2, first.totalPages)
        assertEquals(partial.orderNo, first.content.single().order.orderNo)
        assertEquals(paid.orderNo, second.content.single().order.orderNo)
        assertTrue(beyond.isEmpty)
        assertEquals(2L, beyond.totalElements)
        assertEquals(initialPendingCount + beyond.totalElements, orderRepository.countFulfillmentPending())
        assertEquals(
            listOf(partial.orderNo),
            orderService.listAdmin(adminId, query.copy(status = OrderStatus.SHIPPED))
                .content.map { it.order.orderNo },
        )
        val inTransit = shipmentService.getCustomer(partial.orderNo, dispatched.shipmentNo, partial.customerId)
        assertEquals(ShipmentStatus.IN_TRANSIT, inTransit.shipment.status)
        val customerHistory = orderService.listCustomer(partial.customerId, OrderPageQuery(statuses = setOf(OrderStatus.SHIPPED)))
        assertEquals(setOf(partial.orderNo, fullyShipped.orderNo), customerHistory.content.map { it.order.orderNo }.toSet())
        assertEquals(OrderStatus.SHIPPED, orderService.getCustomer(partial.customerId, partial.orderNo).order.customerFacingStatus)
        val all = orderService.listAdmin(adminId, query.copy(size = 20, fulfillmentPending = false)).content
        assertEquals(4, all.size)
        all.forEach { view ->
            assertEquals(orderService.getAdmin(adminId, view.order.orderNo).capabilities, view.adminCapabilities)
            assertEquals(view.order.orderNo in setOf(paid.orderNo, partial.orderNo), view.adminCapabilities.fulfillmentPending)
        }
    }

    @Test
    @Transactional
    fun `permanent deletion matches capabilities for fulfillment payment and support records`() {
        val adminId = saveAdmin("other-deletion-guards")
        val shipped = saveOrder("DELETE-DEEP-SHIPMENT", OrderStatus.DELETED, OrderStatus.CANCELLED).also {
            it.paymentStatus = OrderPaymentStatus.CANCELLED
        }
        val shippedItem = saveItem(shipped)
        val parcel = saveShipment(shipped, shippedItem, "DELETE-DEEP-PARCEL", ShipmentStatus.DELETED).apply {
            carrierCode = CarrierCode.FOUR_PX
            trackingNo = "DELETE-DEEP-TRACKING"
        }
        val supported = saveOrder("DELETE-DEEP-SUPPORT", OrderStatus.DELETED, OrderStatus.CANCELLED).also {
            it.paymentStatus = OrderPaymentStatus.CANCELLED
        }
        val ticket = supportTicketRepository.saveAndFlush(
            SupportTicket(
                customerId = supported.customerId,
                serviceType = SupportServiceType.AFTER_SALES,
                order = supported,
                subject = "Archived order support",
                content = "Keep this order for its support history.",
            ),
        )
        val referenced = saveOrder("DELETE-DEEP-PAYMENT", OrderStatus.DELETED, OrderStatus.CANCELLED).also {
            it.paymentStatus = OrderPaymentStatus.CANCELLED
            it.stripeCheckoutSessionId = "cs_delete_deep_payment"
        }
        val fullyRefunded = saveOrder("DELETE-DEEP-FULL-REFUND", OrderStatus.REFUNDED).also {
            it.paymentStatus = OrderPaymentStatus.REFUNDED
            it.paymentIntentId = "pi_delete_full_refund"
        }
        val fullyRefundedItem = saveItem(fullyRefunded)
        orderService.delete(adminId, fullyRefunded.orderNo)
        val review = saveOrder("DELETE-DEEP-REVIEW", OrderStatus.COMPLETED).also {
            it.paymentProvider = "alipay"
            it.alipayNoticePendingAt = java.time.LocalDateTime.of(2026, 11, 1, 0, 0)
        }
        orderRepository.flush()
        entityManager.clear()

        val capabilities = orderService.listAdmin(adminId, AdminOrderQuery(customerId = shipped.customerId))
            .content.associate { it.order.orderNo to it.adminCapabilities }
        for (order in listOf(shipped, supported, referenced, fullyRefunded)) {
            val capability = capabilities.getValue(order.orderNo)
            assertEquals(capability, orderService.getAdmin(adminId, order.orderNo).capabilities)
            assertFalse(capability.canPermanentlyDelete)
            assertEquals(
                capability.deletionBlockReason,
                assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }.message,
            )
            assertTrue(orderRepository.existsById(requireNotNull(order.id)))
        }
        assertTrue(capabilities.getValue(shipped.orderNo).deletionBlockReason.orEmpty().contains("远程面单证据"))
        assertEquals(fullyRefunded.id, orderRepository.findByPaymentIntentId("pi_delete_full_refund")?.id)
        assertTrue(orderItemRepository.existsById(requireNotNull(fullyRefundedItem.id)))
        val reviewCapability = capabilities.getValue(review.orderNo)
        assertFalse(reviewCapability.canDelete)
        assertEquals(
            reviewCapability.deletionBlockReason,
            assertFailsWith<OrderStatusException> { orderService.delete(adminId, review.orderNo) }.message,
        )
        assertEquals(OrderStatus.COMPLETED, orderRepository.findById(requireNotNull(review.id)).orElseThrow().status)
        assertTrue(orderItemRepository.existsById(requireNotNull(shippedItem.id)))
        assertTrue(shipmentRepository.existsById(requireNotNull(parcel.id)))
        assertTrue(supportTicketRepository.existsById(requireNotNull(ticket.id)))
    }

    @ParameterizedTest
    @CsvSource(
        "REFUND_CONFIRMED,PENDING,true",
        "REFUND_CONFIRMED,ACKNOWLEDGED,false",
        "REFUND_REQUESTED_NOTICE,NEEDS_REPLAY,true",
        "PAID,SENT,true",
        "PAID,DEAD,true",
        "CANCELLED,PENDING,false",
    )
    @Transactional
    fun `legacy full refunds retain unclosed mail dependencies`(
        eventType: String,
        mailStatus: OutboxEvent.Status,
        blocked: Boolean,
    ) {
        val adminId = saveAdmin("archive-with-mail")
        val order = saveOrder("ARCHIVE-WITH-MAIL", OrderStatus.REFUNDED).apply {
            paymentStatus = OrderPaymentStatus.REFUNDED
        }
        val orderId = requireNotNull(order.id)
        val itemId = requireNotNull(saveItem(order).id)
        val eventId = requireNotNull(outboxEventRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = orderId, eventType = eventType, status = mailStatus,
            ),
        ).id)

        orderService.delete(adminId, order.orderNo)
        entityManager.flush()
        entityManager.clear()

        val capability = orderService.getAdmin(adminId, order.orderNo).capabilities
        val list = orderService.listAdmin(adminId, AdminOrderQuery(status = OrderStatus.DELETED, orderNo = order.orderNo))
        assertEquals(capability, list.content.single().adminCapabilities)
        assertEquals(!blocked, capability.canPermanentlyDelete)
        if (blocked) {
            assertEquals(
                capability.deletionBlockReason,
                assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }.message,
            )
            assertEquals(OrderStatus.DELETED, orderRepository.findById(orderId).orElseThrow().status)
            assertTrue(orderItemRepository.existsById(itemId))
        } else {
            orderService.permanentlyDelete(adminId, order.orderNo)
            assertFalse(orderRepository.existsById(orderId))
            assertFalse(orderItemRepository.existsById(itemId))
        }
        assertEquals(mailStatus, outboxEventRepository.findById(eventId).orElseThrow().status)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Transactional
    fun `an archived order stays protected until an operator closes its legacy inventory task`(closeReview: Boolean) {
        val adminId = saveAdmin("legacy-inventory-review-admin")
        val secondAdminId = saveAdmin("legacy-inventory-review-second-admin")
        val order = saveOrder("LEGACY-INVENTORY-REVIEW", OrderStatus.DELETED, OrderStatus.CANCELLED)
        order.paymentStatus = OrderPaymentStatus.CANCELLED
        val orderId = requireNotNull(order.id)
        val itemId = requireNotNull(saveItem(order).id)
        val reviewId = requireNotNull(outboxEventRepository.saveAndFlush(
            OutboxEvent(
                aggregateType = "ORDER",
                aggregateId = orderId,
                eventType = PaymentInventoryReview.EVENT_TYPE,
                payload = PaymentInventoryReview(
                    orderId, order.orderNo, itemId, 80001, 1, PaymentInventoryOperation.RESTOCK,
                ).encode(),
                status = OutboxEvent.Status.ACKNOWLEDGED,
                acknowledgedAt = Instant.parse("2026-11-01T00:00:00Z"),
            ),
        ).id)
        entityManager.clear()

        val archivedOrders = AdminOrderQuery(status = OrderStatus.DELETED, orderNo = order.orderNo)
        assertFalse(orderService.getAdmin(adminId, order.orderNo).capabilities.canPermanentlyDelete)
        assertFalse(orderService.listAdmin(adminId, archivedOrders).content.single().adminCapabilities.canPermanentlyDelete)
        assertTrue(orderItemRepository.existsById(itemId))
        if (!closeReview) {
            assertFailsWith<OrderStatusException> { orderService.permanentlyDelete(adminId, order.orderNo) }
            assertTrue(orderRepository.existsById(orderId))
            assertTrue(orderItemRepository.existsById(itemId))
            return
        }

        paymentTaskService.resolveInventoryReview(adminId, reviewId, "  已核对并完成库存调整  ")
        entityManager.flush()
        entityManager.clear()
        val resolvedAt = assertNotNull(outboxEventRepository.findById(reviewId).orElseThrow().lastReplayedAt)
        entityManager.clear()

        val duplicate = paymentTaskService.resolveInventoryReview(secondAdminId, reviewId, "重复结案")
        assertEquals(adminId, duplicate.lastReplayedBy)
        assertEquals(resolvedAt, duplicate.lastReplayedAt)
        assertEquals(Instant.parse("2026-11-01T00:00:00Z"), duplicate.acknowledgedAt)
        assertTrue(orderService.getAdmin(adminId, order.orderNo).capabilities.canPermanentlyDelete)
        assertTrue(orderService.listAdmin(adminId, archivedOrders).content.single().adminCapabilities.canPermanentlyDelete)

        orderService.permanentlyDelete(adminId, order.orderNo)
        assertFalse(orderRepository.existsById(orderId))
        assertFalse(orderItemRepository.existsById(itemId))
        val audit = paymentTaskReplayAuditRepository.findAll().single { it.taskId == reviewId }
        assertEquals(adminId, audit.operatorId)
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, audit.previousStatus)
        assertEquals("已核对并完成库存调整", audit.reason)
    }

    @Test
    fun `customer can read failed Stripe refund history on paid and archived orders`() {
        val order = saveOrder("HISTORY-REFUND-FAILED", OrderStatus.REFUNDING)
        val orderId = requireNotNull(order.id)
        val intentId = "pi_failed_history"
        val refundId = "re_failed_history"
        val attemptKey = "history-failed-attempt"
        order.paymentStatus = OrderPaymentStatus.REFUNDING
        order.paymentIntentId = intentId
        order.refundPreviousStatus = OrderStatus.PAID
        order.refundAttemptKey = attemptKey
        orderRepository.saveAndFlush(order)
        `when`(stripeService.listPaymentRefunds(intentId)).thenReturn(
            listOf(
                StripeRefundDetails(
                    PaymentRefund(refundId, intentId, PaymentAmount(order.totalAmount, "USD"), PaymentRefundStatus.FAILED),
                    attemptKey,
                ),
            ),
        )
        try {
            val failed = orderService.queryCustomerRefund(order.customerId, order.orderNo)
            assertEquals(OrderStatus.PAID, failed.orderStatus)
            assertEquals("FAILED", failed.refunds.single().providerRefundStatus)
            val historical = orderRepository.findById(orderId).orElseThrow()
            historical.stripeRefundId = null
            orderRepository.saveAndFlush(historical)
            assertTrue(orderService.getCustomer(order.customerId, order.orderNo).order.hasRefundHistory())
            assertEquals(refundId, orderService.queryCustomerRefund(order.customerId, order.orderNo).refunds.single().stripeRefundId)
            historical.status = OrderStatus.DELETED
            historical.deletedPreviousStatus = OrderStatus.COMPLETED
            orderRepository.saveAndFlush(historical)
            val revision = historical.paymentRevision
            val archived = orderService.queryCustomerRefund(order.customerId, order.orderNo)
            assertEquals(OrderStatus.COMPLETED, archived.orderStatus)
            assertEquals(OrderPaymentStatus.PAID, archived.paymentStatus)
            assertEquals("FAILED", archived.refunds.single().providerRefundStatus)
            val persisted = orderRepository.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.DELETED, persisted.status)
            assertEquals(revision, persisted.paymentRevision)
            assertFalse(persisted.paymentCancellationPending)
            assertFailsWith<OrderNotFoundException> { orderService.queryCustomerRefund(order.customerId + 1, order.orderNo) }
        } finally {
            orderRepository.deleteById(orderId)
        }
    }

    @Test
    fun `cancelled Stripe order remains protected from deletion while remote settlement is pending`() {
        val admin = userRepository.saveAndFlush(
            User(
                email = "order-pending-delete-admin@example.com",
                username = "order-pending-delete-admin",
                password = "encoded-password",
                role = Role.ADMIN,
            ),
        )
        val order = orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = "ORDER-CANCEL-PENDING-DELETE",
                customerId = 7002,
                status = OrderStatus.PENDING_PAYMENT,
                paymentStatus = OrderPaymentStatus.PENDING_PAYMENT,
                stripeCheckoutSessionId = "cs_delete_pending",
                totalAmount = BigDecimal("39.90"),
                shippingAddress = OrderShippingAddress(
                    name = "Pending Delete Test",
                    phone = "+14155550123",
                    country = "US",
                    city = "Austin",
                    address1 = "1 Main St",
                ),
            ),
        )
        val orderId = requireNotNull(order.id)

        org.mockito.Mockito.`when`(checkoutGuard.canRelease(orderId, "cs_delete_pending", null)).thenReturn(true)
        orderService.cancel(order.customerId, order.orderNo, null)
        val cancelled = orderRepository.findById(orderId).orElseThrow()

        assertEquals(OrderStatus.CANCELLED, cancelled.status)
        assertTrue(cancelled.paymentCancellationPending)
        assertFailsWith<OrderStatusException> { orderService.delete(requireNotNull(admin.id), order.orderNo) }
        assertEquals(OrderStatus.CANCELLED, orderRepository.findById(orderId).orElseThrow().status)
        orderRepository.deleteById(orderId)
        userRepository.deleteById(requireNotNull(admin.id))
    }

    private fun saveAdmin(username: String): Long = requireNotNull(
        userRepository.saveAndFlush(
            User(username = username, email = "$username@example.com", password = "encoded-password", role = Role.ADMIN),
        ).id,
    )

    private fun saveOrder(
        orderNo: String,
        status: OrderStatus,
        previousStatus: OrderStatus? = null,
        customerId: Long = 7041,
    ): OrderEntity =
        orderRepository.saveAndFlush(
            OrderEntity(
                orderNo = orderNo,
                customerId = customerId,
                status = status,
                deletedPreviousStatus = previousStatus,
                paymentStatus = OrderPaymentStatus.PAID,
                totalAmount = BigDecimal("20.00"),
                shippingAddress = OrderShippingAddress(
                    name = "Order Customer", phone = "+12025550123", country = "US", city = "Austin", address1 = "1 Main St",
                ),
            ),
        )

    private fun saveItem(order: OrderEntity, quantity: Int = 1): OrderItem = orderItemRepository.saveAndFlush(
        OrderItem(
            order = order,
            productId = 8001,
            variantId = 80001,
            sku = "ORDER-TEST-SKU",
            productSnapshot = "{}",
            quantity = quantity,
        ),
    )

    private fun saveShipment(
        order: OrderEntity,
        item: OrderItem,
        shipmentNo: String,
        status: ShipmentStatus,
        shipped: Boolean = false,
    ): Shipment {
        val shipment = shipmentRepository.saveAndFlush(
            Shipment(
                shipmentNo = shipmentNo,
                orderId = requireNotNull(order.id),
                status = status,
                shippingAddress = order.shippingAddress.copySnapshot(),
                shippedAt = Instant.parse("2026-11-01T00:00:00Z").takeIf { shipped },
                createdBy = 7010,
            ),
        )
        shipmentItemRepository.saveAndFlush(
            ShipmentItem(
                shipment = shipment,
                orderItemId = requireNotNull(item.id),
                orderItemSnapshot = "{}",
                allocationStatus = if (status == ShipmentStatus.DELETED || status == ShipmentStatus.CANCELLED) {
                    AllocationStatus.RELEASED
                } else {
                    AllocationStatus.ALLOCATED
                },
            ),
        )
        return shipment
    }
}
