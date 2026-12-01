package top.foxball.shopmall.service

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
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
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class OrderFinancialDeletionTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
    private val paymentService = mock(OrderPaymentService::class.java)
    private val checkoutGuard = mock(CheckoutCancellationGuard::class.java)
    private val service = OrderServiceImpl(
        orderRepository,
        orderItemRepository,
        mock(ShipmentItemRepository::class.java),
        mock(ProductVariantRepository::class.java),
        mock(UserRepository::class.java),
        mock(UserService::class.java),
        mock(AdminAccessService::class.java),
        mock(DomainEventPublisher::class.java),
        paymentService,
        mock(OrderIdempotencyService::class.java),
        mock(OrderIdempotencyKeyService::class.java),
        mock(OrderNoGenerator::class.java),
        OrderProperties(),
        mock(ObjectMapper::class.java),
        Clock.systemUTC(),
        mock(OutboxEventRepository::class.java),
        mock(ProductRepository::class.java),
        checkoutGuard,
        top.foxball.shopmall.support.NoOpTransactionManager(),
    )

    init {
        org.mockito.Mockito.`when`(checkoutGuard.canRelease(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(true)
    }

    @ParameterizedTest
    @MethodSource("unsettledOrders")
    fun `logical deletion rejects unsettled payments including already deleted legacy orders`(
        status: OrderStatus,
        paymentStatus: OrderPaymentStatus,
        cancellationPending: Boolean,
    ) {
        val order = lockedOrder(status, paymentStatus, cancellationPending)

        assertFailsWith<OrderStatusException> { service.delete(99, order.orderNo) }

        assertEquals(status, order.status)
        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(orderItemRepository)
    }

    @ParameterizedTest
    @EnumSource(
        value = OrderPaymentStatus::class,
        names = ["PROCESSING", "REFUNDING", "REFUND_FAILED", "PAID", "PARTIALLY_REFUNDED"],
    )
    fun `permanent deletion retains orders and items until payments and refunds settle`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val order = lockedOrder(OrderStatus.DELETED, paymentStatus)

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(orderItemRepository)
    }

    @Test
    fun `permanent deletion respects explicit cancellation pending even after payment status is cancelled`() {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.CANCELLED, cancellationPending = true)

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @ParameterizedTest
    @ValueSource(strings = ["stripe-payment", "stripe-refund", "alipay-payment", "alipay-refund"])
    fun `fully refunded orders can be archived but retain channel references`(reference: String) {
        val order = lockedOrder(OrderStatus.REFUNDED, OrderPaymentStatus.REFUNDED).apply {
            when (reference) {
                "stripe-payment" -> paymentIntentId = "pi_settled"
                "stripe-refund" -> stripeRefundId = "re_settled"
                "alipay-payment" -> alipayTradeNo = "trade_settled"
                "alipay-refund" -> {
                    paymentProvider = "alipay"
                    refundAttemptKey = "refund_settled"
                }
                else -> error("Unexpected test reference: $reference")
            }
        }

        service.delete(99, order.orderNo)
        val error = assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        assertEquals("订单有关联渠道支付或退款记录，需保留用于资金对账", error.message)
        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(OrderStatus.REFUNDED, order.deletedPreviousStatus)
        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @Test
    fun `cancelled orders without Stripe references can be permanently deleted`() {
        val order = lockedOrder(OrderStatus.CANCELLED, OrderPaymentStatus.CANCELLED)

        service.delete(99, order.orderNo)
        service.permanentlyDelete(99, order.orderNo)

        assertEquals(OrderStatus.CANCELLED, order.deletedPreviousStatus)
        verify(orderItemRepository).deleteAllByOrderId(requireNotNull(order.id))
        verify(orderRepository).delete(order)
    }

    @Test
    fun `legacy deleted cancellation retains its Stripe reference`() {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.CANCELLED)
        order.paymentIntentId = "pi_legacy"

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @ParameterizedTest
    @EnumSource(value = OrderPaymentStatus::class, names = ["PAID", "PARTIALLY_REFUNDED"])
    fun `settled completed order stays visible to its owner after archiving and cannot be purged`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val order = lockedOrder(OrderStatus.COMPLETED, paymentStatus)
        `when`(orderRepository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)

        service.delete(99, order.orderNo)
        service.delete(99, order.orderNo)

        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(OrderStatus.COMPLETED, order.deletedPreviousStatus)
        assertEquals(OrderStatus.COMPLETED, service.getCustomer(order.customerId, order.orderNo).order.customerFacingStatus)
        val blocked = assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }
        assertEquals("订单已有履约历史，不能永久删除", blocked.message)
        assertEquals(paymentStatus, order.paymentStatus)
        assertFalse(order.paymentCancellationPending)
        verify(orderRepository, never()).delete(order)
        verify(orderItemRepository, never()).deleteAllByOrderId(requireNotNull(order.id))
        verifyNoInteractions(paymentService)
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["SHIPPED", "DELIVERED", "COMPLETED"])
    fun `legacy fulfilled paid archives retain their rows and payments without cancellation compensation`(
        previousStatus: OrderStatus,
    ) {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.PAID)
        order.deletedPreviousStatus = previousStatus
        order.paymentIntentId = "pi_fulfilled"
        `when`(orderRepository.findByOrderNo(order.orderNo)).thenReturn(order)

        val blocked = assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }
        assertEquals("订单已有履约历史，不能永久删除", blocked.message)
        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(previousStatus, order.deletedPreviousStatus)
        assertEquals("pi_fulfilled", order.paymentIntentId)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
        assertFalse(order.paymentCancellationPending)
        verify(orderRepository).lockByOrderNo(order.orderNo)
        verifyNoMoreInteractions(orderRepository)

        if (previousStatus == OrderStatus.SHIPPED) {
            assertFailsWith<OrderNotFoundException> { service.getCustomer(order.customerId, order.orderNo) }
        } else {
            `when`(orderRepository.findByOrderNoAndCustomerId(order.orderNo, order.customerId)).thenReturn(order)
            assertEquals(previousStatus, service.getCustomer(order.customerId, order.orderNo).order.customerFacingStatus)
        }
        verify(orderItemRepository, never()).deleteAllByOrderId(requireNotNull(order.id))
        verifyNoInteractions(paymentService)
    }

    @Test
    fun `admin capabilities batch relationship checks only for eligible archives`() {
        val fulfilled = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.PAID).also {
            it.deletedPreviousStatus = OrderStatus.COMPLETED
        }
        val settled = OrderEntity(
            id = 9002,
            orderNo = "ORDER-SETTLED-DELETE",
            customerId = fulfilled.customerId,
            status = OrderStatus.DELETED,
            deletedPreviousStatus = OrderStatus.CANCELLED,
            paymentStatus = OrderPaymentStatus.CANCELLED,
        )
        val page = PageRequest.of(0, 20)
        val settledIds = listOf(requireNotNull(settled.id))
        `when`(orderRepository.findAllForAdmin(null, null, null, page, false))
            .thenReturn(PageImpl(listOf(fulfilled, settled), page, 2))
        `when`(orderRepository.findIdsWithSupportTickets(settledIds)).thenReturn(settledIds)

        val capabilities = service.listAdmin(99, AdminOrderQuery()).content.associate { it.order.orderNo to it.adminCapabilities }

        assertFalse(capabilities.getValue(fulfilled.orderNo).canPermanentlyDelete)
        assertEquals("订单已有履约历史，不能永久删除", capabilities.getValue(fulfilled.orderNo).deletionBlockReason)
        assertFalse(capabilities.getValue(settled.orderNo).canPermanentlyDelete)
        assertEquals("订单仍有关联售后工单，不能永久删除", capabilities.getValue(settled.orderNo).deletionBlockReason)
        verify(orderRepository).findIdsWithShipments(settledIds)
        verify(orderRepository).findIdsWithSupportTickets(settledIds)
        verify(orderRepository).findIdsWithUnclosedOrderMail(settledIds)
    }

    @ParameterizedTest
    @EnumSource(
        value = OrderPaymentStatus::class,
        names = ["PROCESSING", "REFUNDING", "REFUND_FAILED", "PAID", "PARTIALLY_REFUNDED"],
    )
    fun `fulfillment history does not bypass pending payment or refund protection`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val order = lockedOrder(
            OrderStatus.DELETED,
            paymentStatus,
            cancellationPending = paymentStatus in setOf(OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED),
        )
        order.deletedPreviousStatus = OrderStatus.COMPLETED

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @ParameterizedTest
    @EnumSource(value = OrderPaymentStatus::class, names = ["PAID", "PARTIALLY_REFUNDED"])
    fun `deleted cancelled orders still require compensation`(paymentStatus: OrderPaymentStatus) {
        val order = lockedOrder(OrderStatus.DELETED, paymentStatus)
        order.deletedPreviousStatus = OrderStatus.CANCELLED

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @Test
    fun `fully refunded legacy deleted order can be permanently deleted without previous status`() {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.REFUNDED)

        service.permanentlyDelete(99, order.orderNo)

        verify(orderRepository).delete(order)
    }

    private fun lockedOrder(
        status: OrderStatus,
        paymentStatus: OrderPaymentStatus,
        cancellationPending: Boolean = false,
    ): OrderEntity = OrderEntity(
        id = 9001,
        orderNo = "ORDER-FINANCIAL-DELETE",
        customerId = 5,
        status = status,
        paymentStatus = paymentStatus,
        paymentCancellationPending = cancellationPending,
    ).also { `when`(orderRepository.lockByOrderNo(it.orderNo)).thenReturn(it) }

    companion object {
        @JvmStatic
        fun unsettledOrders(): List<Arguments> =
            listOf(
                OrderStatus.CANCELLED,
                OrderStatus.DELETED,
                OrderStatus.DELIVERED,
                OrderStatus.COMPLETED,
                OrderStatus.REFUNDED,
            ).flatMap { status ->
                listOf(
                    OrderPaymentStatus.PROCESSING,
                    OrderPaymentStatus.REFUNDING,
                    OrderPaymentStatus.REFUND_FAILED,
                ).map { Arguments.of(status, it, false) } +
                    Arguments.of(status, OrderPaymentStatus.CANCELLED, true)
            } + listOf(OrderStatus.CANCELLED, OrderStatus.DELETED).flatMap { status ->
                listOf(OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED)
                    .map { Arguments.of(status, it, false) }
            }
    }
}
