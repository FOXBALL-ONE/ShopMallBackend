package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Transactional
import jakarta.persistence.EntityManager
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.logging.LogRetentionService
import top.foxball.shopmall.logging.RuntimeLoggingManager
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AnnouncementLifecycleScheduler
import top.foxball.shopmall.service.impl.HomeRecommendationLifecycleScheduler
import top.foxball.shopmall.service.impl.OrderDeliveryReconciliationScheduler
import top.foxball.shopmall.service.impl.OrderEventConsumer
import top.foxball.shopmall.service.impl.OrderTimeoutScheduler
import top.foxball.shopmall.service.impl.OutboxRelayScheduler
import top.foxball.shopmall.service.impl.ShipmentMaintenanceScheduler
import top.foxball.shopmall.service.impl.ShipmentTrackingScheduler
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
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

    @MockitoBean
    private lateinit var checkoutGuard: top.foxball.shopmall.service.impl.CheckoutCancellationGuard

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["COMPLETED", "REFUNDED"])
    @Transactional
    fun `settled completed and refunded orders retain deletion history and can be permanently deleted`(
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

        orderService.delete(requireNotNull(admin.id), order.orderNo)
        entityManager.flush()
        entityManager.clear()

        val deleted = orderRepository.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.DELETED, deleted.status)
        assertEquals(previousStatus, deleted.deletedPreviousStatus)
        assertNull(orderRepository.findByOrderNoAndCustomerId(order.orderNo, order.customerId))
        assertTrue(
            orderRepository.findByCustomerIdOrderByCreatedAtDesc(
                order.customerId,
                PageRequest.of(0, 20),
            ).isEmpty,
        )

        orderService.permanentlyDelete(requireNotNull(admin.id), order.orderNo)

        assertFalse(orderRepository.existsById(orderId))
        assertFalse(orderItemRepository.existsById(itemId))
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
}
