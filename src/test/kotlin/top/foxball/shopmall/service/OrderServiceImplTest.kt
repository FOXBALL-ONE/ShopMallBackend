package top.foxball.shopmall.service

import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.OrderServiceImpl
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OrderServiceImplTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
    private val shipmentItemRepository = mock(ShipmentItemRepository::class.java)
    private val variantRepository = mock(ProductVariantRepository::class.java)
    private val productRepository = mock(ProductRepository::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val userService = mock(UserService::class.java)
    private val adminAccessService = mock(AdminAccessService::class.java)
    private val eventPublisher = mock(DomainEventPublisher::class.java)
    private val paymentService = mock(OrderPaymentService::class.java)
    private val outboxRepository = mock(OutboxEventRepository::class.java)
    private val idempotencyService = mock(OrderIdempotencyService::class.java)
    private val orderIdempotencyKeyService = mock(OrderIdempotencyKeyService::class.java)
    private val orderNoGenerator = mock(OrderNoGenerator::class.java)
    private val objectMapper = mock(ObjectMapper::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-07-25T03:00:00Z"), ZoneOffset.UTC)
    private val checkoutGuard = mock(CheckoutCancellationGuard::class.java)
    private val service = OrderServiceImpl(
        orderRepository,
        orderItemRepository,
        shipmentItemRepository,
        variantRepository,
        userRepository,
        userService,
        adminAccessService,
        eventPublisher,
        paymentService,
        idempotencyService,
        orderIdempotencyKeyService,
        orderNoGenerator,
        OrderProperties(),
        objectMapper,
        clock,
        outboxRepository,
        productRepository,
        checkoutGuard,
        top.foxball.shopmall.support.NoOpTransactionManager(),
    )

    init {
        `when`(checkoutGuard.canRelease(anyLong(), any(), any())).thenReturn(true)
    }

    @Test
    fun `place order locks variants in stable order and stores sku snapshots in USD`() {
        val addressId = UUID.randomUUID()
        val customer = User(id = 5, emailVerified = true)
        val address = DeliveryAddressItem(
            id = addressId,
            name = "Alex Doe",
            phone = "+14155550123",
            country = "US",
            city = "Seattle",
            address1 = "1 Market Street",
        )
        val firstVariant = variant(10, 100, "29.50")
        val secondVariant = variant(20, 200, "15.25")
        `when`(userService.getDeliveryAddress(5, addressId)).thenReturn(address)
        val command = PlaceOrderCommand(
            items = listOf(OrderLineCommand(20, 2), OrderLineCommand(10, 1)),
            addressId = addressId,
        )
        val requestHash = OrderIdempotencyService.requestHash(command, CheckoutCurrency.USD)
        `when`(idempotencyService.acquire(5, "request-1", requestHash))
            .thenReturn(OrderIdempotencyService.Acquisition.Acquired("key", "lease", requestHash))
        `when`(orderIdempotencyKeyService.isValidFor(5, "request-1")).thenReturn(true)
        `when`(orderIdempotencyKeyService.consume(5, "request-1")).thenReturn(true)
        `when`(userRepository.findByIdForUpdate(5)).thenReturn(customer)
        `when`(orderRepository.findByCustomerIdOrderByCreatedAtDesc(5, PageRequest.of(0, 1)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(0, 1), 0))
        `when`(variantRepository.findProductIdsByVariantIds(listOf(10L, 20L))).thenReturn(listOf(100L, 200L))
        `when`(productRepository.findAllByIdForUpdate(listOf(100L, 200L)))
            .thenReturn(listOf(requireNotNull(firstVariant.product), requireNotNull(secondVariant.product)))
        `when`(variantRepository.findAllByIdForUpdate(listOf(10L, 20L)))
            .thenReturn(listOf(firstVariant, secondVariant))
        `when`(objectMapper.writeValueAsString(any())).thenReturn("{\"currency\":\"USD\"}")
        `when`(orderNoGenerator.next()).thenReturn("260725030000000001ABCDEFGH")
        `when`(orderRepository.saveAndFlush(any(OrderEntity::class.java))).thenAnswer {
            it.getArgument<OrderEntity>(0).apply { id = 100 }
        }
        `when`(orderItemRepository.saveAllAndFlush(any<List<OrderItem>>())).thenAnswer {
            it.getArgument<List<OrderItem>>(0)
        }
        `when`(eventPublisher.publishInTx(anyString(), anyLong(), anyString(), anyString()))
            .thenReturn(OutboxEvent())
        `when`(variantRepository.decrementStock(10, 1)).thenReturn(1)
        `when`(variantRepository.decrementStock(20, 2)).thenReturn(1)

        TransactionSynchronizationManager.initSynchronization()
        try {
            val result = service.placeOrder(5, command, "request-1")

            assertEquals("USD", result.order.currency)
            assertEquals("stripe", result.order.paymentProvider)
            assertEquals(BigDecimal("60.00"), result.order.totalAmount)
            assertEquals(listOf(10L, 20L), result.items.map(OrderItem::variantId))
            assertEquals(listOf("SKU-10", "SKU-20"), result.items.map(OrderItem::sku))
            assertEquals(listOf(100L, 200L), result.items.map(OrderItem::productId))
            val stockOrder = inOrder(productRepository, variantRepository)
            stockOrder.verify(productRepository).findAllByIdForUpdate(listOf(100L, 200L))
            stockOrder.verify(variantRepository).findAllByIdForUpdate(listOf(10L, 20L))
            stockOrder.verify(variantRepository).decrementStock(10, 1)
            stockOrder.verify(variantRepository).decrementStock(20, 2)
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `customer cancellation restocks by variant and schedules payment compensation`() {
        val order = OrderEntity(
            id = 101,
            orderNo = "ORDER-101",
            customerId = 5,
            status = OrderStatus.PENDING_PAYMENT,
            stripeCheckoutSessionId = "cs_101",
        )
        `when`(checkoutGuard.canRelease(101, "cs_101", null)).thenReturn(true)
        val item = OrderItem(
            id = 201,
            order = order,
            productId = 100,
            variantId = 10,
            sku = "SKU-10",
            quantity = 2,
        )
        val cancelled = OrderEntity(
            id = 101,
            orderNo = order.orderNo,
            customerId = order.customerId,
            status = OrderStatus.CANCELLED,
            stripeCheckoutSessionId = order.stripeCheckoutSessionId,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
        `when`(orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(101)).thenReturn(listOf(item))
        `when`(
            orderRepository.markCancelled(
                101,
                OrderStatus.PENDING_PAYMENT,
                OrderStatus.CANCELLED,
                clock.instant(),
                "customer request",
            ),
        ).thenReturn(1)
        `when`(eventPublisher.publishInTx(anyString(), anyLong(), anyString(), anyString()))
            .thenReturn(OutboxEvent())
        `when`(variantRepository.restock(10, 2)).thenReturn(1)
        `when`(orderRepository.findById(101)).thenReturn(Optional.of(cancelled))

        val result = service.cancel(5, order.orderNo, "customer request")

        assertEquals(OrderStatus.CANCELLED, result.order.status)
        verify(variantRepository).restock(10, 2)
        verify(paymentService).cancelOrRefund(order, "customer-cancel")
    }

    @Test
    fun `customer cannot cancel a payment already processing`() {
        val order = OrderEntity(
            id = 120,
            orderNo = "ORDER-120",
            customerId = 5,
            status = OrderStatus.PENDING_PAYMENT,
            paymentStatus = OrderPaymentStatus.PROCESSING,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        assertFailsWith<OrderStatusException> { service.cancel(5, order.orderNo, null) }

        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(orderItemRepository, variantRepository, eventPublisher, paymentService)
    }

    @Test
    fun `administrator cannot change an order while Stripe still reports processing`() {
        val order = OrderEntity(
            id = 121,
            orderNo = "ORDER-121",
            customerId = 5,
            status = OrderStatus.PENDING_PAYMENT,
            paymentStatus = OrderPaymentStatus.PROCESSING,
        )
        `when`(paymentService.reconcileAdminPayment(99, order.orderNo)).thenReturn(
            adminPaymentView(order, PaymentStatus.PROCESSING),
        )

        listOf(OrderStatus.PAID, OrderStatus.CANCELLED).forEach { target ->
            assertFailsWith<OrderStatusException> { service.updateAdminStatus(99, order.orderNo, target) }
        }

        verify(paymentService, times(2)).reconcileAdminPayment(99, order.orderNo)
        verifyNoInteractions(orderRepository, orderItemRepository, variantRepository, eventPublisher)
    }

    @Test
    fun `customer can complete a delivered order`() {
        val order = OrderEntity(
            id = 105,
            orderNo = "ORDER-105",
            customerId = 5,
            status = OrderStatus.DELIVERED,
            paymentStatus = OrderPaymentStatus.PAID,
            totalAmount = BigDecimal("39.90"),
        )
        val completed = OrderEntity(
            id = 105,
            orderNo = order.orderNo,
            customerId = order.customerId,
            status = OrderStatus.COMPLETED,
            paymentStatus = OrderPaymentStatus.PAID,
            totalAmount = BigDecimal("39.90"),
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
        `when`(
            orderRepository.transitionStatus(
                105,
                OrderStatus.DELIVERED,
                OrderStatus.COMPLETED,
            ),
        ).thenReturn(1)
        `when`(orderRepository.findById(105)).thenReturn(Optional.of(completed))

        val result = service.complete(5, order.orderNo)

        assertEquals(OrderStatus.COMPLETED, result.status)
        verify(eventPublisher).publishInTx("ORDER", 105, "COMPLETED", "{\"orderId\":105}")
    }

    @Test
    fun `customer cannot complete an order before delivery`() {
        val order = OrderEntity(
            id = 106,
            orderNo = "ORDER-106",
            customerId = 5,
            status = OrderStatus.SHIPPED,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
        `when`(
            orderRepository.transitionStatus(
                106,
                OrderStatus.DELIVERED,
                OrderStatus.COMPLETED,
            ),
        ).thenReturn(0)
        `when`(orderRepository.findStatusById(106)).thenReturn(OrderStatus.SHIPPED)

        assertFailsWith<OrderStatusException> {
            service.complete(5, order.orderNo)
        }

        verify(eventPublisher, never()).publishInTx("ORDER", 106, "COMPLETED", "{\"orderId\":106}")
    }

    @Test
    fun `repeating customer completion keeps an order completed without another event`() {
        val order = OrderEntity(
            id = 107,
            orderNo = "ORDER-107",
            customerId = 5,
            status = OrderStatus.COMPLETED,
            paymentStatus = OrderPaymentStatus.PAID,
            totalAmount = BigDecimal("39.90"),
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        val result = service.complete(5, order.orderNo)

        assertEquals(OrderStatus.COMPLETED, result.status)
        verify(orderRepository, never()).transitionStatus(
            107,
            OrderStatus.DELIVERED,
            OrderStatus.COMPLETED,
        )
        verify(eventPublisher, never()).publishInTx("ORDER", 107, "COMPLETED", "{\"orderId\":107}")
    }

    @Test
    fun `legacy archived delivery records completion once without removing the archive flag`() {
        val order = OrderEntity(
            id = 107,
            orderNo = "ORDER-ARCHIVED-107",
            customerId = 5,
            status = OrderStatus.DELETED,
            deletedPreviousStatus = OrderStatus.DELIVERED,
            paymentStatus = OrderPaymentStatus.PAID,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        service.complete(5, order.orderNo)
        val completed = service.complete(5, order.orderNo)

        assertEquals(OrderStatus.DELETED, completed.status)
        assertEquals(OrderStatus.COMPLETED, completed.deletedPreviousStatus)
        assertEquals(OrderPaymentStatus.PAID, completed.paymentStatus)
        verify(orderRepository, never()).transitionStatus(107, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
        verify(eventPublisher).publishInTx("ORDER", 107, "COMPLETED", "{\"orderId\":107}")

        assertFailsWith<OrderNotFoundException> { service.cancel(5, order.orderNo, null) }
        assertFailsWith<OrderNotFoundException> { service.refundCustomer(5, order.orderNo, null) }
        verifyNoInteractions(paymentService, variantRepository)
    }

    @Test
    fun `customer cannot complete another customer's order`() {
        val order = OrderEntity(
            id = 108,
            orderNo = "ORDER-108",
            customerId = 6,
            status = OrderStatus.DELIVERED,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        assertFailsWith<ForbiddenException> {
            service.complete(5, order.orderNo)
        }

        verify(orderRepository, never()).transitionStatus(
            108,
            OrderStatus.DELIVERED,
            OrderStatus.COMPLETED,
        )
    }

    @Test
    fun `administrator reloads the order marked paid by Stripe reconciliation`() {
        val paid = OrderEntity(
            id = 102,
            orderNo = "ORDER-102",
            customerId = 5,
            status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PAID,
            totalAmount = BigDecimal("39.90"),
            paymentIntentId = "pi_102",
        )
        `when`(paymentService.reconcileAdminPayment(99, paid.orderNo)).thenReturn(
            adminPaymentView(paid, PaymentStatus.SUCCEEDED),
        )
        `when`(orderRepository.findByOrderNo(paid.orderNo)).thenReturn(paid)

        val result = service.updateAdminStatus(99, paid.orderNo, OrderStatus.PAID)

        assertEquals(paid, result)
        val sequence = inOrder(adminAccessService, paymentService, orderRepository)
        sequence.verify(adminAccessService).requireAdmin(99)
        sequence.verify(paymentService).reconcileAdminPayment(99, paid.orderNo)
        sequence.verify(orderRepository).findByOrderNo(paid.orderNo)
        verifyNoMoreInteractions(paymentService, orderRepository)
        verifyNoInteractions(orderItemRepository, variantRepository, eventPublisher)
    }

    @Test
    fun `administrator reloads the order cancelled by Stripe reconciliation`() {
        val cancelled = OrderEntity(
            id = 103,
            orderNo = "ORDER-103",
            customerId = 5,
            status = OrderStatus.CANCELLED,
            paymentStatus = OrderPaymentStatus.CANCELLED,
            stripeCheckoutSessionId = "cs_103",
        )
        `when`(paymentService.reconcileAdminPayment(99, cancelled.orderNo)).thenReturn(
            adminPaymentView(cancelled, PaymentStatus.CANCELLED),
        )
        `when`(orderRepository.findByOrderNo(cancelled.orderNo)).thenReturn(cancelled)

        val result = service.updateAdminStatus(99, cancelled.orderNo, OrderStatus.CANCELLED)

        assertEquals(cancelled, result)
        verify(paymentService).reconcileAdminPayment(99, cancelled.orderNo)
        verify(orderRepository).findByOrderNo(cancelled.orderNo)
        verifyNoMoreInteractions(paymentService, orderRepository)
        verifyNoInteractions(orderItemRepository, variantRepository, eventPublisher)
    }

    @Test
    fun `administrator cannot overwrite a non-pending order from the Stripe status editor`() {
        val order = OrderEntity(
            id = 104,
            orderNo = "ORDER-104",
            customerId = 5,
            status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PAID,
            totalAmount = BigDecimal("39.90"),
        )
        `when`(paymentService.reconcileAdminPayment(99, order.orderNo)).thenReturn(
            adminPaymentView(order, PaymentStatus.SUCCEEDED),
        )

        assertFailsWith<OrderStatusException> {
            service.updateAdminStatus(99, order.orderNo, OrderStatus.CANCELLED)
        }

        verify(paymentService).reconcileAdminPayment(99, order.orderNo)
        verifyNoInteractions(orderRepository, orderItemRepository, variantRepository, eventPublisher)
    }

    @Test
    fun `administrator can refund any paid order after fulfillment starts`() {
        val refundableStatuses = listOf(
            OrderStatus.PAID,
            OrderStatus.SHIPPED,
            OrderStatus.DELIVERED,
            OrderStatus.COMPLETED,
        )
        refundableStatuses.forEachIndexed { index, status ->
            val orderId = 109L + index
            val order = OrderEntity(
                id = orderId,
                orderNo = "ORDER-$orderId",
                customerId = 5,
                status = status,
                paymentStatus = OrderPaymentStatus.PAID,
                totalAmount = BigDecimal("39.90"),
                paymentIntentId = "pi-$orderId",
            )
            val refunding = OrderEntity(
                id = orderId,
                orderNo = order.orderNo,
                customerId = order.customerId,
                status = OrderStatus.REFUNDING,
                paymentStatus = OrderPaymentStatus.REFUNDING,
                paymentIntentId = order.paymentIntentId,
            )
            `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
            `when`(
                orderRepository.markRefunding(
                    orderId,
                    setOf(status),
                    OrderPaymentStatus.PAID,
                    OrderStatus.REFUNDING,
                    OrderPaymentStatus.REFUNDING,
                    LocalDateTime.of(2026, 7, 25, 3, 0),
                    "fulfillment-refund",
                    "fulfillment-refund",
                    "admin approved a post-payment refund",
                ),
            ).thenAnswer {
                assertEquals(status, order.refundPreviousStatus)
                assertEquals(OrderPaymentStatus.PAID, order.refundPreviousPaymentStatus)
                val attemptKey = assertNotNull(order.refundAttemptKey)
                assertEquals(attemptKey, UUID.fromString(attemptKey).toString())
                assertNull(order.stripeRefundId)
                1
            }
            `when`(orderRepository.findById(orderId)).thenReturn(Optional.of(refunding))
            `when`(orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId)).thenReturn(emptyList())

            val result = service.refund(
                99,
                order.orderNo,
                "fulfillment-refund",
                "admin approved a post-payment refund",
            )

            assertEquals(OrderStatus.REFUNDING, result.order.status)
            assertEquals(OrderPaymentStatus.REFUNDING, result.order.paymentStatus)
            verify(paymentService).requestRefund(refunding)
        }
    }

    @Test
    fun `new refund after failure gets another attempt and clears the previous Stripe refund`() {
        val order = OrderEntity(
            id = 122,
            orderNo = "ORDER-122",
            customerId = 5,
            status = OrderStatus.SHIPPED,
            paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED,
            totalAmount = BigDecimal("39.90"),
            stripeRefundId = "re_failed",
            refundAttemptKey = "previous-attempt",
            refundPreviousStatus = OrderStatus.PAID,
            refundPreviousPaymentStatus = OrderPaymentStatus.PAID,
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
        `when`(orderRepository.findById(122)).thenReturn(Optional.of(order))
        `when`(
            orderRepository.markRefunding(
                122,
                setOf(OrderStatus.SHIPPED),
                OrderPaymentStatus.PARTIALLY_REFUNDED,
                OrderStatus.REFUNDING,
                OrderPaymentStatus.REFUNDING,
                LocalDateTime.now(clock),
                null,
                null,
                null,
            ),
        ).thenAnswer {
            assertEquals(OrderStatus.SHIPPED, order.refundPreviousStatus)
            assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, order.refundPreviousPaymentStatus)
            assertNull(order.stripeRefundId)
            order.status = OrderStatus.REFUNDING
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            1
        }

        service.refund(99, order.orderNo, null, null)
        val firstAttempt = assertNotNull(order.refundAttemptKey)
        assertNotEquals("previous-attempt", firstAttempt)

        // 模拟支付服务处理失败后恢复原状态，但保留失败退款标识。
        order.status = OrderStatus.SHIPPED
        order.paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
        order.stripeRefundId = "re_failed_again"
        service.refund(99, order.orderNo, null, null)

        assertNotEquals(firstAttempt, order.refundAttemptKey)
        assertNull(order.stripeRefundId)
        verify(paymentService, times(2)).requestRefund(order)
    }

    @Test
    fun `administrator retries compensation for cancelled and deleted orders without changing their status`() {
        var orderId = 130L
        listOf(OrderStatus.CANCELLED, OrderStatus.DELETED).forEach { status ->
            listOf(
                OrderPaymentStatus.REFUND_FAILED,
                OrderPaymentStatus.PAID,
                OrderPaymentStatus.PARTIALLY_REFUNDED,
            ).forEach { paymentStatus ->
                val id = orderId++
                val order = OrderEntity(
                    id = id,
                    orderNo = "ORDER-$id",
                    customerId = 5,
                    status = status,
                    paymentStatus = paymentStatus,
                    stripeRefundId = "re_old_$id",
                    totalAmount = BigDecimal("39.90"),
                    refundAttemptKey = "old-$id",
                    paymentCancellationPending = false,
                )
                `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
                `when`(orderRepository.findById(id)).thenReturn(Optional.of(order))
                `when`(
                    orderRepository.markRefunding(
                        id,
                        setOf(status),
                        paymentStatus,
                        status,
                        OrderPaymentStatus.REFUNDING,
                        LocalDateTime.now(clock),
                        null,
                        null,
                        null,
                    ),
                ).thenAnswer {
                    assertEquals(status, order.refundPreviousStatus)
                    assertEquals(paymentStatus, order.refundPreviousPaymentStatus)
                    assertNotEquals("old-$id", order.refundAttemptKey)
                    assertNull(order.stripeRefundId)
                    assertEquals(true, order.paymentCancellationPending)
                    order.paymentStatus = OrderPaymentStatus.REFUNDING
                    1
                }

                val result = service.refund(99, order.orderNo, null, null)

                assertEquals(status, result.order.status)
                assertEquals(OrderPaymentStatus.REFUNDING, result.order.paymentStatus)
                assertEquals(true, result.order.paymentCancellationPending)
                verify(paymentService).requestRefund(order)
            }
        }
    }

    @Test
    fun `repeated refund requests preserve attempt snapshots and do not queue another refund`() {
        listOf(OrderStatus.REFUNDING, OrderStatus.CANCELLED, OrderStatus.DELETED).forEachIndexed { index, status ->
            val order = OrderEntity(
                id = 140L + index,
                orderNo = "ORDER-REPEAT-$index",
                customerId = 5,
                status = status,
                paymentStatus = OrderPaymentStatus.REFUNDING,
                stripeRefundId = "re_current_$index",
                refundAttemptKey = "attempt-$index",
                refundPreviousStatus = if (status == OrderStatus.REFUNDING) OrderStatus.PAID else status,
                refundPreviousPaymentStatus = OrderPaymentStatus.PAID,
                refundReason = "original reason",
            )
            `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
            `when`(orderRepository.findById(requireNotNull(order.id))).thenReturn(Optional.of(order))
            `when`(orderRepository.findStatusById(requireNotNull(order.id))).thenReturn(status)

            service.refund(99, order.orderNo, "different reason", null)
            if (status == OrderStatus.REFUNDING) service.refundCustomer(5, order.orderNo, null, null)

            assertEquals("attempt-$index", order.refundAttemptKey)
            assertEquals("re_current_$index", order.stripeRefundId)
            assertEquals("original reason", order.refundReason)
            assertEquals(if (status == OrderStatus.REFUNDING) OrderStatus.PAID else status, order.refundPreviousStatus)
            assertEquals(OrderPaymentStatus.PAID, order.refundPreviousPaymentStatus)
            verify(orderRepository, times(if (status == OrderStatus.REFUNDING) 2 else 1))
                .lockByOrderNo(order.orderNo)
        }
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(paymentService, eventPublisher)
    }

    @Test
    fun `customer cannot replay an administrator refund for a shipped order`() {
        val order = OrderEntity(
            id = 144,
            orderNo = "ORDER-144",
            customerId = 5,
            status = OrderStatus.REFUNDING,
            paymentStatus = OrderPaymentStatus.REFUNDING,
            refundPreviousStatus = OrderStatus.SHIPPED,
            refundPreviousPaymentStatus = OrderPaymentStatus.PAID,
            refundAttemptKey = "admin-attempt",
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        assertFailsWith<OrderStatusException> { service.refundCustomer(5, order.orderNo, null, null) }

        assertEquals("admin-attempt", order.refundAttemptKey)
        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(paymentService, eventPublisher)
    }

    @Test
    fun `customer cannot refund a legacy paid order that has already shipped`() {
        val order = OrderEntity(
            id = 146,
            orderNo = "ORDER-146",
            customerId = 5,
            status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED,
            totalAmount = BigDecimal("39.90"),
            shippedAt = clock.instant(),
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

        assertFailsWith<OrderStatusException> { service.refundCustomer(5, order.orderNo, null, null) }

        assertNull(order.refundAttemptKey)
        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(paymentService, eventPublisher)
    }

    @Test
    fun `new refund rejects unpaid processing and already refunded payments without changing diagnostics`() {
        listOf(
            OrderPaymentStatus.PENDING_PAYMENT,
            OrderPaymentStatus.PROCESSING,
            OrderPaymentStatus.CANCELLED,
            OrderPaymentStatus.REFUNDED,
        ).forEachIndexed { index, paymentStatus ->
            val order = OrderEntity(
                id = 160L + index,
                orderNo = "ORDER-INVALID-REFUND-$index",
                customerId = 5,
                status = OrderStatus.PAID,
                paymentStatus = paymentStatus,
                refundAttemptKey = "old-$index",
                stripeRefundId = "re_old_$index",
            )
            `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

            assertFailsWith<OrderStatusException> { service.refund(99, order.orderNo, null, null) }
            assertFailsWith<OrderStatusException> { service.refundCustomer(5, order.orderNo, null, null) }

            assertEquals("old-$index", order.refundAttemptKey)
            assertEquals("re_old_$index", order.stripeRefundId)
            verify(orderRepository, times(2)).lockByOrderNo(order.orderNo)
        }
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(paymentService, eventPublisher)
    }

    @Test
    fun `customer can refund the remaining amount only before shipping`() {
        val order = OrderEntity(
            id = 145,
            orderNo = "ORDER-145",
            customerId = 5,
            status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED,
            totalAmount = BigDecimal("39.90"),
            stripeRefundId = "re_partial",
        )
        `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)
        `when`(orderRepository.findById(145)).thenReturn(Optional.of(order))
        `when`(
            orderRepository.markRefunding(
                145,
                setOf(OrderStatus.PAID),
                OrderPaymentStatus.PARTIALLY_REFUNDED,
                OrderStatus.REFUNDING,
                OrderPaymentStatus.REFUNDING,
                LocalDateTime.now(clock),
                null,
                null,
                null,
            ),
        ).thenAnswer {
            order.status = OrderStatus.REFUNDING
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            1
        }

        val result = service.refundCustomer(5, order.orderNo, null, null)

        assertEquals(OrderStatus.REFUNDING, result.order.status)
        assertEquals(OrderStatus.PAID, order.refundPreviousStatus)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, order.refundPreviousPaymentStatus)
        assertNull(order.stripeRefundId)
        verify(paymentService).requestRefund(order)
    }

    @Test
    fun `customer cannot refund cancelled shipped or deleted orders`() {
        listOf(OrderStatus.CANCELLED, OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
            .forEachIndexed { index, status ->
                val order = OrderEntity(
                    id = 150L + index,
                    orderNo = "ORDER-CUSTOMER-$index",
                    customerId = 5,
                    status = status,
                    paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED,
                    totalAmount = BigDecimal("39.90"),
                )
                `when`(orderRepository.lockByOrderNo(order.orderNo)).thenReturn(order)

                assertFailsWith<OrderStatusException> { service.refundCustomer(5, order.orderNo, null, null) }
                assertNull(order.refundAttemptKey)
            }
        val deleted = OrderEntity(id = 155, orderNo = "ORDER-DELETED", customerId = 5, status = OrderStatus.DELETED)
        `when`(orderRepository.lockByOrderNo(deleted.orderNo)).thenReturn(deleted)

        assertFailsWith<OrderNotFoundException> { service.refundCustomer(5, deleted.orderNo, null, null) }
        verifyNoInteractions(paymentService, eventPublisher)
    }

    private fun adminPaymentView(order: OrderEntity, providerStatus: PaymentStatus) = AdminOrderPaymentView(
        orderNo = order.orderNo,
        orderStatus = order.status,
        paymentStatus = order.paymentStatus,
        provider = PaymentProviderId("stripe"),
        providerStatus = providerStatus,
        querySource = AdminOrderPaymentQuerySource.PAYMENT_INTENT,
        paymentIntentId = order.paymentIntentId,
        checkoutSessionId = order.stripeCheckoutSessionId,
        paymentIntentStatus = null,
        checkoutSessionStatus = null,
        checkoutPaymentStatus = null,
        amount = null,
        amountMatchesOrder = null,
        failureCode = null,
        failureMessage = null,
    )

    private fun variant(variantId: Long, productId: Long, price: String): ProductVariant {
        val product = Product(
            id = productId,
            productType = ProductType(id = 1, code = "DRESS", name = "Dress"),
            name = "Product $productId",
            status = Product.Status.ACTIVE,
        )
        return ProductVariant(
            id = variantId,
            sku = "SKU-$variantId",
            size = "M",
            color = "Blue",
            price = BigDecimal(price),
            warehouseVolume = 10,
            status = ProductVariant.Status.ACTIVE,
            optionSignature = "signature-$variantId",
        ).also(product::addVariant)
    }
}
