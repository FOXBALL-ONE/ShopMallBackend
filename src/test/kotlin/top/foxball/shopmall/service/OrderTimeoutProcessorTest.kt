package top.foxball.shopmall.service

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.service.impl.OrderTimeoutProcessor
import top.foxball.shopmall.service.impl.CheckoutCancellationGuard
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals

class OrderTimeoutProcessorTest {
    private val orderRepository = mock(OrderRepository::class.java)
    private val itemRepository = mock(OrderItemRepository::class.java)
    private val productVariantRepository = mock(ProductVariantRepository::class.java)
    private val paymentService = mock(OrderPaymentService::class.java)
    private val eventPublisher = mock(DomainEventPublisher::class.java)
    private val clock = Clock.fixed(Instant.parse("2026-07-25T08:00:00Z"), ZoneOffset.UTC)
    private val checkoutGuard = mock(CheckoutCancellationGuard::class.java)
    private val processor = OrderTimeoutProcessor(
        orderRepository,
        itemRepository,
        productVariantRepository,
        paymentService,
        eventPublisher,
        clock,
        checkoutGuard,
        top.foxball.shopmall.support.NoOpTransactionManager(),
    )

    init {
        `when`(checkoutGuard.canRelease(anyLong(), any(), any())).thenReturn(true)
    }

    @Test
    fun `winner of timeout transition restocks and schedules payment compensation`() {
        val order = OrderEntity(
            id = 10,
            orderNo = "ORDER-10",
            expiresAt = clock.instant().minusSeconds(1),
        )
        val item = OrderItem(productId = 30, variantId = 3, sku = "TIMEOUT-3", quantity = 2)
        `when`(orderRepository.lockById(10)).thenReturn(order)
        `when`(itemRepository.findAllByOrder_IdOrderByVariantIdAsc(10)).thenReturn(listOf(item))
        `when`(orderRepository.markExpiredUnpaidCancelled(10, clock.instant(), "PAYMENT_TIMEOUT")).thenReturn(1)
        `when`(productVariantRepository.restock(3, 2)).thenReturn(1)

        processor.cancelExpired(10)

        verify(orderRepository).markExpiredUnpaidCancelled(10, clock.instant(), "PAYMENT_TIMEOUT")
        verify(productVariantRepository).restock(3, 2)
        verify(paymentService).cancelOrRefund(order, "timeout-refund")
        verify(eventPublisher).recordStockMovement("ORDER-10", 3, 2, OrderStockMovementKind.ORDER_TIMEOUT)
        verify(eventPublisher).publishInTx("ORDER", 10, "TIMEOUT", "{\"orderId\":10}")
        verify(eventPublisher).publishInTx("ORDER", 10, "CANCELLED", "{\"orderId\":10}")
        verifyNoMoreInteractions(productVariantRepository, paymentService, eventPublisher)
    }

    @Test
    fun `order expiring exactly now is cancelled`() {
        val order = OrderEntity(id = 11, orderNo = "ORDER-11", expiresAt = clock.instant())
        `when`(orderRepository.lockById(11)).thenReturn(order)
        `when`(orderRepository.markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")).thenReturn(1)
        `when`(itemRepository.findAllByOrder_IdOrderByVariantIdAsc(11)).thenReturn(emptyList())

        processor.cancelExpired(11)

        verify(orderRepository).markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")
        verify(eventPublisher).publishInTx("ORDER", 11, "TIMEOUT", "{\"orderId\":11}")
        verify(eventPublisher).publishInTx("ORDER", 11, "CANCELLED", "{\"orderId\":11}")
        verify(paymentService).cancelOrRefund(order, "timeout-refund")
    }

    @ParameterizedTest
    @EnumSource(
        value = OrderPaymentStatus::class,
        names = ["PENDING_PAYMENT"],
        mode = EnumSource.Mode.EXCLUDE,
    )
    fun `processing or settled payment is never timed out`(paymentStatus: OrderPaymentStatus) {
        val order = OrderEntity(
            id = 11,
            orderNo = "ORDER-11",
            paymentStatus = paymentStatus,
            expiresAt = clock.instant().minusSeconds(86_400),
        )
        `when`(orderRepository.lockById(11)).thenReturn(order)

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
        assertEquals(paymentStatus, order.paymentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
    }

    @ParameterizedTest
    @EnumSource(
        value = OrderStatus::class,
        names = ["PENDING_PAYMENT"],
        mode = EnumSource.Mode.EXCLUDE,
    )
    fun `order outside pending payment is never timed out`(status: OrderStatus) {
        val order = OrderEntity(
            id = 11,
            orderNo = "ORDER-11",
            status = status,
            expiresAt = clock.instant().minusSeconds(1),
        )
        `when`(orderRepository.lockById(11)).thenReturn(order)

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
        assertEquals(status, order.status)
    }

    @Test
    fun `order whose expiry is still in the future is not cancelled`() {
        val order = OrderEntity(id = 11, orderNo = "ORDER-11", expiresAt = clock.instant().plusNanos(1))
        `when`(orderRepository.lockById(11)).thenReturn(order)

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
    }

    @Test
    fun `order without an expiry is not cancelled`() {
        val order = OrderEntity(id = 11, orderNo = "ORDER-11", expiresAt = null)
        `when`(orderRepository.lockById(11)).thenReturn(order)

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
    }

    @Test
    fun `missing order has no side effects`() {
        `when`(orderRepository.lockById(11)).thenReturn(null)

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
    }

    @Test
    fun `payment entering processing after the read loses timeout CAS without side effects`() {
        val order = OrderEntity(id = 11, orderNo = "ORDER-11", expiresAt = clock.instant().minusSeconds(1))
        `when`(orderRepository.lockById(11)).thenReturn(order)
        `when`(orderRepository.markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")).thenAnswer {
            order.paymentStatus = OrderPaymentStatus.PROCESSING
            0
        }

        processor.cancelExpired(11)

        verify(orderRepository).lockById(11)
        verify(orderRepository).markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")
        verifyNoMoreInteractions(orderRepository)
        verifyNoInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
        assertEquals(OrderPaymentStatus.PROCESSING, order.paymentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
    }

    @Test
    fun `repeated stale reads release inventory and publish events only for the CAS winner`() {
        val order = OrderEntity(
            id = 11,
            orderNo = "ORDER-11",
            paymentIntentId = "pi_11",
            expiresAt = clock.instant().minusSeconds(1),
        )
        `when`(orderRepository.lockById(11)).thenReturn(order)
        `when`(orderRepository.findStatusById(11)).thenReturn(OrderStatus.PENDING_PAYMENT)
        `when`(orderRepository.findPaymentStatusById(11)).thenReturn(OrderPaymentStatus.PENDING_PAYMENT)
        `when`(itemRepository.findAllByOrder_IdOrderByVariantIdAsc(11)).thenReturn(
            listOf(OrderItem(productId = 40, variantId = 4, sku = "TIMEOUT-4", quantity = 1)),
        )
        `when`(orderRepository.markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")).thenReturn(1, 0, 0)
        `when`(productVariantRepository.restock(4, 1)).thenReturn(1)

        repeat(3) { processor.cancelExpired(11) }

        verify(orderRepository, times(3)).markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")
        verify(itemRepository).findAllByOrder_IdOrderByVariantIdAsc(11)
        verify(productVariantRepository).restock(4, 1)
        verify(checkoutGuard, times(3)).canRelease(11, null, "pi_11")
        verify(paymentService).cancelOrRefund(order, "timeout-refund")
        verify(eventPublisher).recordStockMovement("ORDER-11", 4, 1, OrderStockMovementKind.ORDER_TIMEOUT)
        verify(eventPublisher).publishInTx("ORDER", 11, "TIMEOUT", "{\"orderId\":11}")
        verify(eventPublisher).publishInTx("ORDER", 11, "CANCELLED", "{\"orderId\":11}")
        verifyNoMoreInteractions(itemRepository, productVariantRepository, paymentService, eventPublisher)
    }

    @Test
    fun `expired order with a submitted PaymentIntent is reconciled before cancellation`() {
        val order = OrderEntity(
            id = 12,
            orderNo = "ORDER-12",
            paymentIntentId = "pi_12",
            expiresAt = clock.instant().minusSeconds(1),
        )
        `when`(orderRepository.lockById(12)).thenReturn(order)
        `when`(orderRepository.findStatusById(12)).thenReturn(OrderStatus.PENDING_PAYMENT)
        `when`(orderRepository.findPaymentStatusById(12)).thenReturn(OrderPaymentStatus.PROCESSING)
        `when`(checkoutGuard.canRelease(12, null, "pi_12")).thenAnswer {
            order.paymentStatus = OrderPaymentStatus.PROCESSING
            false
        }

        processor.cancelExpired(12)

        verify(checkoutGuard).canRelease(12, null, "pi_12" )
        verify(orderRepository).lockById(12)
        verify(orderRepository, never()).markExpiredUnpaidCancelled(12, clock.instant(), "PAYMENT_TIMEOUT")
        verifyNoInteractions(itemRepository, productVariantRepository, eventPublisher)
        assertEquals(OrderPaymentStatus.PROCESSING, order.paymentStatus)
        assertEquals(OrderStatus.PENDING_PAYMENT, order.status)
    }

    @Test
    fun `successful provider payment wins over the local timeout`() {
        val order = OrderEntity(
            id = 13,
            orderNo = "ORDER-13",
            paymentIntentId = "pi_13",
            expiresAt = clock.instant().minusSeconds(1),
        )
        `when`(orderRepository.lockById(13)).thenReturn(order)
        `when`(checkoutGuard.canRelease(13, null, "pi_13")).thenAnswer {
            order.status = OrderStatus.PAID
            order.paymentStatus = OrderPaymentStatus.PAID
            false
        }
        `when`(orderRepository.findStatusById(13)).thenReturn(OrderStatus.PAID)
        `when`(orderRepository.findPaymentStatusById(13)).thenReturn(OrderPaymentStatus.PAID)

        processor.cancelExpired(13)

        verify(checkoutGuard).canRelease(13, null, "pi_13" )
        verify(orderRepository, never()).markExpiredUnpaidCancelled(13, clock.instant(), "PAYMENT_TIMEOUT")
        verifyNoInteractions(itemRepository, productVariantRepository, eventPublisher)
        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(OrderPaymentStatus.PAID, order.paymentStatus)
    }

    @Test
    fun `failed restock records a review and completes timeout`() {
        val order = OrderEntity(id = 11, orderNo = "ORDER-11", expiresAt = clock.instant().minusSeconds(1))
        val item = OrderItem(productId = 40, variantId = 4, sku = "TIMEOUT-4", quantity = 1)
        `when`(orderRepository.lockById(11)).thenReturn(order)
        `when`(orderRepository.markExpiredUnpaidCancelled(11, clock.instant(), "PAYMENT_TIMEOUT")).thenReturn(1)
        `when`(itemRepository.findAllByOrder_IdOrderByVariantIdAsc(11)).thenReturn(
            listOf(item),
        )
        `when`(productVariantRepository.restock(4, 1)).thenReturn(0)

        processor.cancelExpired(11)

        verify(eventPublisher).recordRestockReview(order, item)
        verify(eventPublisher).publishInTx("ORDER", 11, "TIMEOUT", """{"orderId":11}""")
        verify(eventPublisher).publishInTx("ORDER", 11, "CANCELLED", """{"orderId":11}""")
        verify(paymentService).cancelOrRefund(order, "timeout-refund")
    }
}
