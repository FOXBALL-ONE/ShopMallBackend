package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Page
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.service.PaymentTaskScope
import java.time.Instant
import java.time.LocalDateTime

private const val PHYSICAL_SHIPMENT =
    "(s.shippedAt is not null or s.deliveredAt is not null " +
        "or s.status in ('IN_TRANSIT', 'OUT_FOR_DELIVERY', 'DELIVERED'))"

private const val HISTORICAL_FULFILLMENT_WITHOUT_DETAIL =
    "(o.status = 'SHIPPED' or o.shippedAt is not null or o.deliveredAt is not null) " +
        "and not exists (select si.id from ShipmentItem si join si.shipment s " +
        "where s.orderId = o.id and $PHYSICAL_SHIPMENT " +
        "and si.orderItemId in (select oi.id from OrderItem oi where oi.order.id = o.id))"

private const val PENDING_FULFILLMENT =
    "o.status in ('PAID', 'SHIPPED') and not ($HISTORICAL_FULFILLMENT_WITHOUT_DETAIL) and exists (" +
        "select oi.id from OrderItem oi where oi.order.id = o.id and oi.quantity > coalesce((" +
        "select sum(si.quantity) from ShipmentItem si join si.shipment s " +
        "where si.orderItemId = oi.id and s.orderId = o.id and s.status <> 'CANCELLED' " +
        "and $PHYSICAL_SHIPMENT" +
        "), 0))"

private const val ARCHIVED_FULFILLMENT_HISTORY = "o.deletedPreviousStatus in ('COMPLETED', 'DELIVERED')"
private const val REFUNDED_COMPLETION_HISTORY = "o.refundPreviousStatus = 'COMPLETED'"
private const val REFUNDED_DELIVERY_HISTORY = "(o.refundPreviousStatus = 'DELIVERED' or o.deliveredAt is not null)"
private const val CUSTOMER_HISTORY_FILTER =
    "o.customerId = :customerId and (" +
        "(o.status <> 'DELETED' and o.status in :statuses) or " +
        "(o.status = 'DELETED' and (($ARCHIVED_FULFILLMENT_HISTORY and o.deletedPreviousStatus in :statuses) or " +
        "(o.deletedPreviousStatus = 'REFUNDED' and (($REFUNDED_COMPLETION_HISTORY and o.refundPreviousStatus in :statuses) " +
        "or ($REFUNDED_DELIVERY_HISTORY and (o.refundPreviousStatus is null or not ($REFUNDED_COMPLETION_HISTORY)) " +
        "and o.deletedPreviousStatus in :statuses))))))"

private const val ADMIN_ORDER_FILTER =
    "(:status is null or o.status = :status) and " +
        "(:customerId is null or o.customerId = :customerId) and " +
        "(:orderNo is null or o.orderNo = :orderNo) and " +
        "(:fulfillmentPending = false or ($PENDING_FULFILLMENT))"

interface OrderRepository : JpaRepository<OrderEntity, Long> {
    @Query(
        "select o.id from OrderEntity o where o.id > :after and " +
            "(o.paymentStatus in ('PROCESSING', 'REFUNDING') or o.alipayNoticePendingAt is not null " +
            "or (o.paymentCancellationPending = true and o.paymentStatus <> 'REFUND_FAILED') " +
            "or (o.paymentStatus = 'REFUND_FAILED' and coalesce(o.paymentProvider, 'stripe') = 'stripe' " +
            "and (o.paymentIntentId is not null or o.stripeCheckoutSessionId is not null)) " +
            "or (o.status = 'PENDING_PAYMENT' and (o.stripeCheckoutSessionId is not null or o.alipayStartedAt is not null))) " +
            "order by o.id",
    )
    fun findPaymentRecoveryIds(@Param("after") after: Long, pageable: Pageable): List<Long>

    fun countByPaymentProviderAndAlipayStartedAtIsNotNullAndPaymentStatusIn(
        paymentProvider: String,
        paymentStatus: Collection<OrderPaymentStatus>,
    ): Long

    @Query(
        "select o.id from OrderEntity o where o.id > :after and o.paidAt >= :since " +
            "and o.paymentIntentId is not null and o.paymentCancellationPending = false " +
            "and o.paymentStatus in ('PAID', 'PARTIALLY_REFUNDED', 'REFUNDED') order by o.id",
    )
    fun findRecentCollectedPaymentIds(
        @Param("after") after: Long,
        @Param("since") since: Instant,
        pageable: Pageable,
    ): List<Long>

    @Query("select o.id from OrderEntity o where o.customerId in :customerIds order by o.id")
    fun findIdsByCustomerIdIn(@Param("customerIds") customerIds: Collection<Long>): List<Long>

    @Modifying(flushAutomatically = true)
    @Query("delete from OrderEntity o where o.id in :orderIds")
    fun deleteAllByIdIn(@Param("orderIds") orderIds: Collection<Long>): Int

    fun countByStatus(status: OrderStatus): Long

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.id = :id")
    fun lockById(@Param("id") id: Long): OrderEntity?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.orderNo = :orderNo")
    fun lockByOrderNo(@Param("orderNo") orderNo: String): OrderEntity?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.orderNo = :orderNo and o.customerId = :customerId")
    fun lockByOrderNoAndCustomerId(
        @Param("orderNo") orderNo: String,
        @Param("customerId") customerId: Long,
    ): OrderEntity?

    fun findByOrderNo(orderNo: String): OrderEntity?

    @Query(
        "select o from OrderEntity o where o.orderNo = :orderNo and o.customerId = :customerId " +
            "and (o.status <> 'DELETED' or $ARCHIVED_FULFILLMENT_HISTORY or " +
            "(o.deletedPreviousStatus = 'REFUNDED' and ($REFUNDED_COMPLETION_HISTORY or $REFUNDED_DELIVERY_HISTORY)))",
    )
    fun findByOrderNoAndCustomerId(
        @Param("orderNo") orderNo: String,
        @Param("customerId") customerId: Long,
    ): OrderEntity?

    @Query("select max(o.createdAt) from OrderEntity o where o.customerId = :customerId")
    fun findLatestCreationTime(@Param("customerId") customerId: Long): Instant?

    @Query(
        value = "select o from OrderEntity o where $CUSTOMER_HISTORY_FILTER order by o.createdAt desc, o.id desc",
        countQuery = "select count(o) from OrderEntity o where $CUSTOMER_HISTORY_FILTER",
    )
    fun findCustomerHistory(
        @Param("customerId") customerId: Long,
        @Param("statuses") statuses: Collection<OrderStatus>,
        pageable: Pageable,
    ): Page<OrderEntity>

    @Query(
        value = "select o from OrderEntity o where $ADMIN_ORDER_FILTER order by o.createdAt desc, o.id desc",
        countQuery = "select count(o) from OrderEntity o where $ADMIN_ORDER_FILTER",
    )
    fun findAllForAdmin(
        @Param("status") status: OrderStatus?,
        @Param("customerId") customerId: Long?,
        @Param("orderNo") orderNo: String?,
        pageable: Pageable,
        @Param("fulfillmentPending") fulfillmentPending: Boolean = false,
    ): Page<OrderEntity>

    @Query("select count(o) from OrderEntity o where $PENDING_FULFILLMENT")
    fun countFulfillmentPending(): Long

    @Query("select o.id from OrderEntity o where o.id in :orderIds and $PENDING_FULFILLMENT")
    fun findFulfillmentPendingIds(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    @Query("select count(o) from OrderEntity o where o.id = :orderId and $HISTORICAL_FULFILLMENT_WITHOUT_DETAIL")
    fun countHistoricalFulfillmentWithoutDetail(@Param("orderId") orderId: Long): Long

    @Query("select distinct s.orderId from Shipment s where s.orderId in :orderIds")
    fun findIdsWithShipments(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    @Query("select distinct t.order.id from SupportTicket t where t.order.id in :orderIds")
    fun findIdsWithSupportTickets(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    @Query(
        "select distinct e.aggregateId from OutboxEvent e where e.aggregateType = 'ORDER' " +
            "and e.aggregateId in :orderIds and e.status <> 'ACKNOWLEDGED' " +
            "and e.eventType in ('PAID', 'REFUND_REQUESTED_NOTICE', 'REFUND_CONFIRMED')",
    )
    fun findIdsWithUnclosedOrderMail(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    /** 人工结案同时登记确认状态、操作时间和操作员。旧版的投递确认仍需保留。 */
    @Query(
        "select distinct e.aggregateId from OutboxEvent e " +
            "where e.aggregateType = 'ORDER' and e.eventType = :eventType and e.aggregateId in :orderIds " +
            "and (e.status <> 'ACKNOWLEDGED' or ${PaymentTaskScope.MISSING_INVENTORY_RESOLUTION})",
    )
    fun findIdsWithOpenInventoryReviews(
        @Param("orderIds") orderIds: Collection<Long>,
        @Param("eventType") eventType: String,
    ): List<Long>

    fun findByPaymentIntentId(paymentIntentId: String): OrderEntity?

    fun findByStripeCheckoutSessionId(sessionId: String): OrderEntity?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.paymentIntentId = :paymentIntentId")
    fun lockByPaymentIntentId(@Param("paymentIntentId") paymentIntentId: String): OrderEntity?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.stripeCheckoutSessionId = :sessionId")
    fun lockByStripeCheckoutSessionId(@Param("sessionId") sessionId: String): OrderEntity?

    @Query("select o.status from OrderEntity o where o.id = :id")
    fun findStatusById(@Param("id") id: Long): OrderStatus?

    @Query("select o.paymentStatus from OrderEntity o where o.id = :id")
    fun findPaymentStatusById(@Param("id") id: Long): OrderPaymentStatus?

    @Query("select o.orderNo from OrderEntity o where o.id = :id")
    fun findOrderNoById(@Param("id") id: Long): String?

    // 按 id 游标推进分页扫描,避免固定 offset 漏扫超出首页的订单
    @Query("select o.id from OrderEntity o where o.status = :status and o.id > :after order by o.id")
    fun findIdsByStatusAfter(@Param("status") status: OrderStatus, @Param("after") after: Long, pageable: Pageable): List<Long>

    @Query("select max(o.id) from OrderEntity o")
    fun findAutoReceiptScanUpperId(): Long?

    @Query(
        "select o.id from OrderEntity o where o.id > :afterId and o.id <= :upperId " +
            "and o.status = 'DELIVERED' and o.paymentStatus in ('PAID', 'PARTIALLY_REFUNDED') " +
            "and o.paidAt is not null and o.createdAt between :firstEligible and :latestEligible order by o.id",
    )
    fun findAutoReceiptCandidateIds(
        @Param("afterId") afterId: Long,
        @Param("upperId") upperId: Long,
        @Param("firstEligible") firstEligible: Instant,
        @Param("latestEligible") latestEligible: Instant,
        pageable: Pageable,
    ): List<Long>

    @Query(
        "select o.id from OrderEntity o where o.status = :status " +
            "and o.paymentStatus = 'PENDING_PAYMENT' " +
            "and o.expiresAt is not null and o.expiresAt <= :now order by o.expiresAt, o.id",
    )
    fun findExpiredPendingIds(
        @Param("now") now: Instant,
        @Param("status") status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        pageable: Pageable,
    ): List<Long>

    @Query(
        "select o.id from OrderEntity o where o.id > :afterId and o.status = :status " +
            "and o.paymentStatus = 'PENDING_PAYMENT' " +
            "and o.expiresAt is not null and o.expiresAt <= :now order by o.id",
    )
    fun findExpiredPendingIdsAfter(
        @Param("now") now: Instant,
        @Param("afterId") afterId: Long,
        @Param("status") status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        pageable: Pageable,
    ): List<Long>

    @Query(
        "select o.id from OrderEntity o where o.id > :afterId and o.status = :status " +
            "and o.paymentStatus = 'PENDING_PAYMENT' " +
            "and o.expiresAt is not null and o.expiresAt <= :now " +
            "and o.id not in :excludedIds order by o.id",
    )
    fun findExpiredPendingIdsAfterExcluding(
        @Param("now") now: Instant,
        @Param("afterId") afterId: Long,
        @Param("excludedIds") excludedIds: Collection<Long>,
        @Param("status") status: OrderStatus = OrderStatus.PENDING_PAYMENT,
        pageable: Pageable,
    ): List<Long>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.stripeCheckoutSessionId = :sessionId, o.paymentIntentId = :paymentIntentId " +
            "where o.id = :id and o.status = :status and o.paymentStatus = 'PENDING_PAYMENT' " +
            "and o.stripeCheckoutSessionId is null",
    )
    fun attachStripeCheckoutSession(
        @Param("id") id: Long,
        @Param("sessionId") sessionId: String,
        @Param("paymentIntentId") paymentIntentId: String?,
        @Param("status") status: OrderStatus = OrderStatus.PENDING_PAYMENT,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.paymentIntentId = :paymentIntentId " +
            "where o.stripeCheckoutSessionId = :sessionId and o.paymentIntentId is null",
    )
    fun attachPaymentIntentToStripeCheckoutSession(
        @Param("sessionId") sessionId: String,
        @Param("paymentIntentId") paymentIntentId: String,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update OrderEntity o set o.status = :next where o.id = :id and o.status = :expected")
    fun transitionStatus(
        @Param("id") id: Long,
        @Param("expected") expected: OrderStatus,
        @Param("next") next: OrderStatus,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :next, o.paymentStatus = 'PAID', o.paidAt = :at " +
            "where o.id = :id and o.status = :expected",
    )
    fun markPaid(
        @Param("id") id: Long,
        @Param("expected") expected: OrderStatus,
        @Param("next") next: OrderStatus,
        @Param("at") at: Instant,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.paymentStatus = :paymentStatus " +
            "where o.id = :id and o.paymentStatus = :expectedPaymentStatus",
    )
    fun transitionPaymentStatus(
        @Param("id") id: Long,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("paymentStatus") paymentStatus: OrderPaymentStatus,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :nextStatus, o.paymentStatus = :nextPaymentStatus, " +
            "o.refundRequestedAt = :at, o.cancelReason = :reason, " +
            "o.refundReason = :refundReason, o.refundReasonDetail = :refundReasonDetail " +
            "where o.id = :id and o.status in :expectedStatuses and o.paymentStatus = :expectedPaymentStatus",
    )
    fun markRefunding(
        @Param("id") id: Long,
        @Param("expectedStatuses") expectedStatuses: Collection<OrderStatus>,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("nextStatus") nextStatus: OrderStatus,
        @Param("nextPaymentStatus") nextPaymentStatus: OrderPaymentStatus,
        @Param("at") at: LocalDateTime,
        @Param("reason") reason: String?,
        @Param("refundReason") refundReason: String?,
        @Param("refundReasonDetail") refundReasonDetail: String?,
    ): Int

    @org.springframework.transaction.annotation.Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.stripeRefundId = :stripeRefundId " +
            "where o.id = :id and o.status = :status and o.paymentStatus = :paymentStatus " +
            "and (o.stripeRefundId is null or o.stripeRefundId = :stripeRefundId)",
    )
    fun recordStripeRefund(
        @Param("id") id: Long,
        @Param("status") status: OrderStatus,
        @Param("paymentStatus") paymentStatus: OrderPaymentStatus,
        @Param("stripeRefundId") stripeRefundId: String,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :nextStatus, o.paymentStatus = :nextPaymentStatus, " +
            "o.stripeRefundId = :stripeRefundId, o.refundedAt = :at " +
            "where o.id = :id and o.status = :expectedStatus and o.paymentStatus = :expectedPaymentStatus",
    )
    fun markRefunded(
        @Param("id") id: Long,
        @Param("expectedStatus") expectedStatus: OrderStatus,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("nextStatus") nextStatus: OrderStatus,
        @Param("nextPaymentStatus") nextPaymentStatus: OrderPaymentStatus,
        @Param("stripeRefundId") stripeRefundId: String,
        @Param("at") at: LocalDateTime,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :nextStatus, o.paymentStatus = :nextPaymentStatus, " +
            "o.stripeRefundId = :stripeRefundId, o.refundedAt = :at " +
            "where o.id = :id and o.status = :expectedStatus and o.paymentStatus = :expectedPaymentStatus",
    )
    fun markPartiallyRefunded(
        @Param("id") id: Long,
        @Param("expectedStatus") expectedStatus: OrderStatus,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("nextStatus") nextStatus: OrderStatus,
        @Param("nextPaymentStatus") nextPaymentStatus: OrderPaymentStatus,
        @Param("stripeRefundId") stripeRefundId: String,
        @Param("at") at: LocalDateTime,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :nextStatus, o.paymentStatus = :nextPaymentStatus, " +
            "o.stripeRefundId = null " +
            "where o.id = :id and o.status = :expectedStatus and o.paymentStatus = :expectedPaymentStatus",
    )
    fun revertRefunding(
        @Param("id") id: Long,
        @Param("expectedStatus") expectedStatus: OrderStatus,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("nextStatus") nextStatus: OrderStatus,
        @Param("nextPaymentStatus") nextPaymentStatus: OrderPaymentStatus,
    ): Int

    @org.springframework.transaction.annotation.Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.paymentStatus = :nextPaymentStatus, o.refundRequestedAt = :at " +
            "where o.id = :id and o.status = :status and o.paymentStatus = :expectedPaymentStatus",
    )
    fun markCancelledOrderRefunding(
        @Param("id") id: Long,
        @Param("status") status: OrderStatus,
        @Param("expectedPaymentStatus") expectedPaymentStatus: OrderPaymentStatus,
        @Param("nextPaymentStatus") nextPaymentStatus: OrderPaymentStatus,
        @Param("at") at: LocalDateTime,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :next, o.paymentStatus = 'CANCELLED', " +
            "o.cancelledAt = :at, o.cancelReason = :reason, " +
            "o.paymentCancellationPending = case when o.stripeCheckoutSessionId is not null " +
            "or o.paymentIntentId is not null then true else false end " +
            "where o.id = :id and o.status = :expected and o.paymentStatus = 'PENDING_PAYMENT'",
    )
    fun markCancelled(
        @Param("id") id: Long,
        @Param("expected") expected: OrderStatus,
        @Param("next") next: OrderStatus,
        @Param("at") at: Instant,
        @Param("reason") reason: String?,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = 'CANCELLED', o.paymentStatus = 'CANCELLED', " +
            "o.cancelledAt = :at, o.cancelReason = :reason, " +
            "o.paymentCancellationPending = case when o.stripeCheckoutSessionId is not null " +
            "or o.paymentIntentId is not null then true else false end " +
            "where o.id = :id and o.status = 'PENDING_PAYMENT' and o.paymentStatus = 'PENDING_PAYMENT' " +
            "and o.expiresAt is not null and o.expiresAt <= :at",
    )
    fun markExpiredUnpaidCancelled(
        @Param("id") id: Long,
        @Param("at") at: Instant,
        @Param("reason") reason: String,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :next, o.shippedAt = :at " +
            "where o.id = :id and o.status = :expected",
    )
    fun markShipped(
        @Param("id") id: Long,
        @Param("expected") expected: OrderStatus,
        @Param("next") next: OrderStatus,
        @Param("at") at: Instant,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update OrderEntity o set o.status = :next, o.deliveredAt = :at " +
            "where o.id = :id and o.status = :expected",
    )
    fun markDelivered(
        @Param("id") id: Long,
        @Param("expected") expected: OrderStatus,
        @Param("next") next: OrderStatus,
        @Param("at") at: Instant,
    ): Int
}
