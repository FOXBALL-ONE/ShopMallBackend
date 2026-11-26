package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageRequest
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.impl.OrderDeliveryReconciliationScheduler

class OrderDeliveryReconciliationSchedulerTest {
    @Test
    fun `failing and still shipped orders do not starve later orders or prevent cursor wrap`() {
        val orders = mock(OrderRepository::class.java)
        val shipments = mock(ShipmentService::class.java)
        val scheduler = OrderDeliveryReconciliationScheduler(orders, shipments)
        val page = PageRequest.of(0, 50)
        val oldest = (1L..50L).toList()
        `when`(orders.findIdsByStatusAfter(OrderStatus.SHIPPED, 0, page))
            .thenReturn(oldest, listOf(1L, 50L))
        `when`(orders.findIdsByStatusAfter(OrderStatus.SHIPPED, 50, page))
            .thenReturn(listOf(51L, 52L))
        doThrow(IllegalStateException("failed order")).doNothing().`when`(shipments).reconcileOrderDelivery(1L)

        scheduler.reconcile()
        for (id in oldest) verify(shipments).reconcileOrderDelivery(id)
        verifyNoMoreInteractions(shipments)

        scheduler.reconcile()
        verify(shipments).reconcileOrderDelivery(51L)
        verify(shipments).reconcileOrderDelivery(52L)
        verifyNoMoreInteractions(shipments)

        scheduler.reconcile()
        verify(shipments, times(2)).reconcileOrderDelivery(1L)
        verify(shipments, times(2)).reconcileOrderDelivery(50L)
        verifyNoMoreInteractions(shipments)
    }
}
