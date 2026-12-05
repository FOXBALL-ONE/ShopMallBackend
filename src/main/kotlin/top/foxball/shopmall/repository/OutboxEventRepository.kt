package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.PaymentSettlementEvidence
import java.time.Instant

internal const val PAYMENT_TASK_QUERY_SCOPE = "((e.aggregateType = 'ORDER' and e.eventType in :orderEventTypes) " +
    "or (e.aggregateType = 'PAYMENT' and e.eventType = 'STRIPE_WEBHOOK') or ${OutboxMailReview.SHIPMENT_TASK_QUERY})"

interface PaymentTaskStatusCount {
    val status: OutboxEvent.Status
    val count: Long
    val oldestCreatedAt: Instant?
}

interface OutboxEventRepository : JpaRepository<OutboxEvent, Long> {
    /** 重放、消费确认与失败记录共用行锁，调用方必须处于事务内。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from OutboxEvent e where e.id = :id")
    fun lockById(@Param("id") id: Long): OutboxEvent?

    fun findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
    ): OutboxEvent?

    @Query(
        "select e.id from OutboxEvent e where ${OutboxMailReview.SHIPMENT_MAIL_QUERY} " +
            "and ${OutboxMailReview.UNCERTAIN_QUERY} and e.aggregateId = :shipmentId and e.status in :statuses " +
            "order by e.id desc",
    )
    fun findShipmentMailReviewTaskIds(
        @Param("shipmentId") shipmentId: Long,
        @Param("statuses") statuses: Collection<OutboxEvent.Status>,
    ): List<Long>

    fun findAllByAggregateTypeAndAggregateIdAndEventType(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
    ): List<OutboxEvent>

    fun findAllByAggregateTypeAndAggregateIdAndEventTypeOrderByCreatedAtDescIdDesc(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
        pageable: Pageable,
    ): Page<OutboxEvent>

    @Query(
        "select e from OutboxEvent e where e.aggregateType = 'ADMIN_INVENTORY' and e.aggregateId = :operatorId " +
            "and e.eventType = 'STOCK_ADJUSTMENT_COMMITTED' and locate(:payloadPrefix, e.payload) = 1",
    )
    fun findCommittedStockAdjustment(
        @Param("operatorId") operatorId: Long,
        @Param("payloadPrefix") payloadPrefix: String,
    ): OutboxEvent?

    @Query(
        "select e from OutboxEvent e where e.aggregateType = 'SUPPORT_TICKET' and e.aggregateId = :actorId " +
            "and e.eventType = 'SUPPORT_TICKET_REQUEST_COMMITTED' and e.status = :status " +
            "and e.acknowledgedAt > :after and locate(:payloadPrefix, e.payload) = 1",
    )
    fun findCommittedSupportTicketRequest(
        @Param("actorId") actorId: Long,
        @Param("status") status: OutboxEvent.Status,
        @Param("after") after: Instant,
        @Param("payloadPrefix") payloadPrefix: String,
    ): OutboxEvent?

    @Modifying
    @Query(
        "delete from OutboxEvent e where e.aggregateType = 'SUPPORT_TICKET' " +
            "and e.eventType = 'SUPPORT_TICKET_REQUEST_COMMITTED' and e.status = :status and e.acknowledgedAt <= :before",
    )
    fun deleteExpiredSupportTicketRequests(
        @Param("status") status: OutboxEvent.Status,
        @Param("before") before: Instant,
    ): Int

    fun existsByAggregateTypeAndAggregateIdAndEventTypeAndStatus(
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
        status: OutboxEvent.Status,
    ): Boolean

    @Query(
        "select e.payload from OutboxEvent e where e.aggregateType = 'ORDER' " +
            "and e.aggregateId = :orderId and e.eventType = 'REFUND_CONFIRMED'",
    )
    fun findRefundConfirmationPayloads(@Param("orderId") orderId: Long): List<String>

    @Query(
        "select e from OutboxEvent e where $PAYMENT_TASK_QUERY_SCOPE " +
            "and e.status in :statuses " +
            "and (:taskId is null or e.id = :taskId) " +
            "and (:orderId is null or (e.aggregateType = 'ORDER' and e.aggregateId = :orderId) " +
            "or (e.aggregateType = 'SHIPMENT' and exists " +
            "(select 1 from Shipment s where s.id = e.aggregateId and s.orderId = :orderId))) " +
            "order by e.createdAt desc, e.id desc",
    )
    fun findPaymentTasks(
        @Param("orderEventTypes") orderEventTypes: Collection<String>,
        @Param("statuses") statuses: Collection<OutboxEvent.Status>,
        pageable: Pageable,
        @Param("orderId") orderId: Long? = null,
        @Param("taskId") taskId: Long? = null,
    ): Page<OutboxEvent>

    fun countByAggregateTypeAndEventTypeAndStatusIn(
        aggregateType: String,
        eventType: String,
        statuses: Collection<OutboxEvent.Status>,
    ): Long

    @Query(
        "select e.status as status, count(e) as count, min(e.createdAt) as oldestCreatedAt " +
            "from OutboxEvent e where $PAYMENT_TASK_QUERY_SCOPE " +
            "group by e.status",
    )
    fun summarizePaymentTasks(
        @Param("orderEventTypes") orderEventTypes: Collection<String>,
    ): List<PaymentTaskStatusCount>

    @Modifying(flushAutomatically = true)
    @Query(
        "delete from OutboxEvent e where e.aggregateType = :aggregateType and e.aggregateId in :aggregateIds",
    )
    fun deleteAllByAggregateTypeAndAggregateIdIn(
        @Param("aggregateType") aggregateType: String,
        @Param("aggregateIds") aggregateIds: Collection<Long>,
    ): Int

    @Query(
        value = """
            select * from domain_outbox
            where (status = 'PENDING' and (next_attempt_at is null or next_attempt_at <= :now))
               or (status = 'SENT' and (
                    ((substring(last_error_code, 1, 13) = 'OUTBOX_LEASE:'
                        or substring(last_error_code, 1, 12) in
                            ('${OutboxMailReview.PREPARATION_PREFIX}', '${OutboxMailReview.ATTEMPT_PREFIX}'))
                        and next_attempt_at <= :now)
                    or (coalesce(substring(last_error_code, 1, 13), '') <> 'OUTBOX_LEASE:'
                        and coalesce(substring(last_error_code, 1, 12), '') not in
                            ('${OutboxMailReview.PREPARATION_PREFIX}', '${OutboxMailReview.ATTEMPT_PREFIX}')
                        and next_attempt_at <= :sentBefore)
               ))
            order by created_at, id
            limit 100
            for update skip locked
        """,
        nativeQuery = true,
    )
    fun lockRelayBatch(
        @Param("now") now: Instant,
        @Param("sentBefore") sentBefore: Instant,
    ): List<OutboxEvent>

    @Modifying
    @Query(
        """
        delete from OutboxEvent e
        where e.status = :status
          and e.eventType not in ('PAYMENT_DISPUTE', 'PAYMENT_INVENTORY_REVIEW', 'ALIPAY_REFUND_REJECTED',
              '${PaymentSettlementEvidence.RECEIPT}', '${PaymentSettlementEvidence.UNDATED_RECEIPT}',
              '${PaymentSettlementEvidence.REFUND_REVERSAL}',
              'REFUND_CONFIRMED', 'REFUND_REQUESTED_NOTICE', 'STOCK_ADJUSTMENT_COMMITTED', 'ORDER_STOCK_MOVEMENT')
          and not (e.aggregateType = 'SUPPORT_TICKET' and e.eventType = 'SUPPORT_TICKET_REQUEST_COMMITTED')
          and (e.lastErrorCode is null or e.lastErrorCode <> '${OutboxMailReview.CLOSED_ERROR}')
          and e.acknowledgedAt is not null and e.acknowledgedAt < :before
          and not exists (
              select 1 from OrderEntity o
              where e.aggregateId > 0 and o.id = e.aggregateId and o.status = 'PENDING_PAYMENT'
                and (
                    (e.aggregateType = 'PAYMENT' and e.eventType = 'STRIPE_WEBHOOK')
                    or (
                        e.aggregateType = 'ORDER' and e.eventType = 'STRIPE_CHECKOUT_CREATION'
                        and o.paymentStatus = 'PENDING_PAYMENT'
                        and coalesce(o.paymentProvider, 'stripe') = 'stripe'
                        and o.stripeCheckoutSessionId is null and o.expiresAt > instant
                    )
                )
          )
        """,
    )
    fun deleteAcknowledgedBefore(
        @Param("status") status: OutboxEvent.Status,
        @Param("before") before: Instant,
    ): Int
}
