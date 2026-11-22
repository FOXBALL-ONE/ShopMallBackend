package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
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

class OrderFinancialDeletionTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val orderItemRepository = mock(OrderItemRepository::class.java)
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
        mock(OrderPaymentService::class.java),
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

    @Test
    fun `fully refunded cancelled orders can be permanently deleted with Stripe references`() {
        val order = lockedOrder(OrderStatus.CANCELLED, OrderPaymentStatus.REFUNDED)
        order.paymentIntentId = "pi_settled"
        order.stripeCheckoutSessionId = "cs_settled"
        order.stripeRefundId = "re_settled"

        service.delete(99, order.orderNo)
        service.permanentlyDelete(99, order.orderNo)

        assertEquals(OrderStatus.DELETED, order.status)
        verify(orderItemRepository).deleteAllByOrderId(requireNotNull(order.id))
        verify(orderRepository).delete(order)
        verify(orderRepository).flush()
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
    fun `legacy deleted cancellation retains its Stripe reference until full refund`() {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.CANCELLED)
        order.paymentIntentId = "pi_legacy"

        assertFailsWith<OrderStatusException> { service.permanentlyDelete(99, order.orderNo) }

        verify(orderRepository, never()).delete(order)
        verifyNoInteractions(orderItemRepository)
    }

    @ParameterizedTest
    @EnumSource(value = OrderPaymentStatus::class, names = ["PAID", "PARTIALLY_REFUNDED"])
    fun `settled completed order retains its previous status and can be permanently deleted`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val order = lockedOrder(OrderStatus.COMPLETED, paymentStatus)

        service.delete(99, order.orderNo)
        service.delete(99, order.orderNo)

        assertEquals(OrderStatus.DELETED, order.status)
        assertEquals(OrderStatus.COMPLETED, order.deletedPreviousStatus)
        service.permanentlyDelete(99, order.orderNo)
        verify(orderItemRepository).deleteAllByOrderId(requireNotNull(order.id))
        verify(orderRepository).delete(order)
        verify(orderRepository).flush()
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["SHIPPED", "DELIVERED", "COMPLETED"])
    fun `deleted paid orders with fulfillment history do not require cancellation compensation`(
        previousStatus: OrderStatus,
    ) {
        val order = lockedOrder(OrderStatus.DELETED, OrderPaymentStatus.PAID)
        order.deletedPreviousStatus = previousStatus
        order.paymentIntentId = "pi_fulfilled"

        service.permanentlyDelete(99, order.orderNo)

        verify(orderRepository).delete(order)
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
