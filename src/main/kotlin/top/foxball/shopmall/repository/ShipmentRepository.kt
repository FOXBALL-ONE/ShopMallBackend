package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Page
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.locks.ReentrantLock
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import java.time.Instant

private const val IS_LATEST_SHIPMENT_TASK =
    "not exists (select newer.id from OutboxEvent newer where newer.aggregateType = e.aggregateType " +
        "and newer.aggregateId = e.aggregateId and newer.eventType = e.eventType and newer.id > e.id)"

private const val CURRENT_SHIPMENT_TASK_ERROR =
    "exists (select e.id from OutboxEvent e where e.aggregateType = 'SHIPMENT' and e.aggregateId = s.id " +
        "and e.status in ('DEAD', 'NEEDS_REPLAY') " +
        "and ((e.eventType = 'SHIPMENT_LABEL_REQUESTED' and s.trackingNo is null " +
        "and s.status in ('LABEL_PENDING', 'CANCEL_PENDING')) " +
        "or (e.eventType = 'SHIPMENT_CANCEL_REQUESTED' and s.status = 'CANCEL_PENDING') " +
        "or (e.eventType = 'SHIPMENT_DISPATCHED' and s.status in ('IN_TRANSIT', 'OUT_FOR_DELIVERY', 'DELIVERED') " +
        "and exists (select o.id from OrderEntity o where o.id = s.orderId and o.status <> 'DELETED'))) " +
        "and $IS_LATEST_SHIPMENT_TASK)"

interface ShipmentIdentity {
    val shipmentId: Long
    val orderId: Long
}

interface ShipmentRepository : JpaRepository<Shipment, Long>, ShipmentRepositoryCustom {
    @Query("select s.id from Shipment s where s.orderId in :orderIds order by s.id")
    fun findIdsByOrderIdIn(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    @Modifying(flushAutomatically = true)
    @Query("delete from Shipment s where s.id in :shipmentIds")
    fun deleteAllByIdIn(@Param("shipmentIds") shipmentIds: Collection<Long>): Int

    fun countByStatus(status: ShipmentStatus): Long

    fun countByLastTrackErrorIsNotNull(): Long

    fun findByShipmentNo(shipmentNo: String): Shipment?

    @Query("select s.id as shipmentId, s.orderId as orderId from Shipment s where s.shipmentNo = :shipmentNo")
    fun findIdentityByShipmentNo(@Param("shipmentNo") shipmentNo: String): ShipmentIdentity?

    @Query(
        "select s.id as shipmentId, s.orderId as orderId from Shipment s " +
            "where s.carrierCode = :carrierCode and s.trackingNoNormalized = :trackingNo",
    )
    fun findTrackingIdentities(
        @Param("carrierCode") carrierCode: CarrierCode,
        @Param("trackingNo") trackingNoNormalized: String,
    ): List<ShipmentIdentity>

    @Query(
        "select count(s) from Shipment s " +
            "where s.carrierCode = :carrierCode and s.status = :labelPending " +
            "and s.trackingNoNormalized is null " +
            "and exists (select e.id from OutboxEvent e where e.aggregateType = 'SHIPMENT' " +
            "and e.aggregateId = s.id and e.eventType = 'SHIPMENT_LABEL_REQUESTED' " +
            "and e.status in :activeTaskStatuses and $IS_LATEST_SHIPMENT_TASK)",
    )
    fun countPendingRemoteTrackingAssociations(
        @Param("carrierCode") carrierCode: CarrierCode,
        @Param("labelPending") labelPending: ShipmentStatus,
        @Param("activeTaskStatuses") activeTaskStatuses: Collection<OutboxEvent.Status>,
    ): Long

    fun findByShipmentNoAndStatusNot(shipmentNo: String, status: ShipmentStatus): Shipment?

    @Query("select s from Shipment s where s.id = :id")
    fun findByIdWithoutLock(@Param("id") id: Long): Shipment?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Shipment s where s.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): Shipment?

    @Query("select s.orderId from Shipment s where s.id = :id")
    fun findOrderIdById(@Param("id") id: Long): Long?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Shipment s where s.orderId = :orderId order by s.id")
    fun lockAllByOrderId(@Param("orderId") orderId: Long): List<Shipment>

    fun findAllByOrderIdOrderByCreatedAtAsc(orderId: Long): List<Shipment>

    fun countByOrderId(orderId: Long): Long

    fun findAllByOrderIdAndStatusNotOrderByCreatedAtAsc(
        orderId: Long,
        status: ShipmentStatus,
    ): List<Shipment>

    @Query(
        "select s from Shipment s where " +
            "((:status is null and s.status <> :deleted) or s.status = :status) and " +
            "(:carrier is null or s.carrierCode = :carrier) and " +
            "(:orderNo is null or s.orderId in " +
            "(select o.id from OrderEntity o where o.orderNo = :orderNo)) and " +
            "(:trackingNo = '' or lower(s.trackingNo) like lower(concat('%', :trackingNo, '%'))) and " +
            "(:hasError is null or :hasError = case " +
            "when s.lastTrackError is not null or $CURRENT_SHIPMENT_TASK_ERROR then true else false end) " +
            "order by s.createdAt desc, s.id desc",
    )
    fun findAllForAdmin(
        @Param("status") status: ShipmentStatus?,
        @Param("deleted") deleted: ShipmentStatus,
        @Param("carrier") carrier: CarrierCode?,
        @Param("orderNo") orderNo: String?,
        @Param("trackingNo") trackingNo: String,
        @Param("hasError") hasError: Boolean?,
        pageable: Pageable,
    ): Page<Shipment>

    @Query(
        "select s from Shipment s where s.nextTrackPollAt is not null " +
            "and s.nextTrackPollAt <= :now and s.status in :statuses order by s.nextTrackPollAt",
    )
    fun findDueForTracking(
        @Param("now") now: Instant,
        @Param("statuses") statuses: Collection<ShipmentStatus>,
        pageable: Pageable,
    ): List<Shipment>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Shipment s where s.id = :id and s.status = :status")
    fun deleteByIdAndStatus(
        @Param("id") id: Long,
        @Param("status") status: ShipmentStatus,
    ): Int

    // 条件 UPDATE 是权威幂等与防回退点：只接受单向前进的源状态，重复/乱序事件返回 0 行。
    // clearAutomatically=true 会清空持久化上下文，调用方不得再用旧实体生成 payload 或响应。

    /** 登记下次轮询时间（仅 polling 适配器在发出时调用）。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.nextTrackPollAt = :at where s.id = :id",
    )
    fun scheduleNextPoll(
        @Param("id") id: Long,
        @Param("at") at: Instant,
    ): Int

    /** 摘要只在事件排序更晚时覆盖；乱序旧事件照常留痕但不回退摘要。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.lastTrackStatus = :status, s.lastTrackAt = :at, " +
            "s.lastTrackEventId = :eventId, s.lastTrackLocation = :location " +
            "where s.id = :id and " +
            "(s.lastTrackAt is null or s.lastTrackAt < :at or " +
            "(s.lastTrackAt = :at and (s.lastTrackEventId is null or s.lastTrackEventId < :eventId)))",
    )
    fun updateLastTrackIfNewer(
        @Param("id") id: Long,
        @Param("status") status: String,
        @Param("at") at: Instant,
        @Param("eventId") eventId: String,
        @Param("location") location: String?,
    ): Int
    // 条件 UPDATE 是权威幂等与防回退点：只接受单向前进的源状态，重复/乱序事件返回 0 行。
    // clearAutomatically=true 会清空持久化上下文，调用方不得再用旧实体生成 payload 或响应。
    // 与 OrderRepository.markShipped 一致：状态作为显式参数传入，不在接口上设默认值
    // （Kotlin 接口默认值对调用方不可见，会让位置参数错位）。

    /** LABEL_PENDING → LABEL_CREATED；取消竞态下不覆盖 CANCEL_PENDING。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next, s.trackingNo = :trackingNo, " +
            "s.trackingNoNormalized = :normalized, s.carrierLabelUrl = :labelUrl, " +
            "s.trackingUrl = :trackingUrl " +
            "where s.id = :id and s.status = :expected",
    )
    fun markLabelCreated(
        @Param("id") id: Long,
        @Param("expected") expected: ShipmentStatus,
        @Param("next") next: ShipmentStatus,
        @Param("trackingNo") trackingNo: String,
        @Param("normalized") normalized: String?,
        @Param("labelUrl") labelUrl: String?,
        @Param("trackingUrl") trackingUrl: String?,
    ): Int

    /** LABEL_CREATED → IN_TRANSIT；写 shippedAt。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next, s.shippedAt = :at " +
            "where s.id = :id and s.status = :expected",
    )
    fun markInTransit(
        @Param("id") id: Long,
        @Param("expected") expected: ShipmentStatus,
        @Param("next") next: ShipmentStatus,
        @Param("at") at: Instant,
    ): Int

    /** IN_TRANSIT → OUT_FOR_DELIVERY。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next where s.id = :id and s.status = :expected",
    )
    fun markOutForDelivery(
        @Param("id") id: Long,
        @Param("expected") expected: ShipmentStatus,
        @Param("next") next: ShipmentStatus,
    ): Int

    /** IN_TRANSIT / OUT_FOR_DELIVERY → DELIVERED；写 deliveredAt。不接受 CANCELLED 复活。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next, s.deliveredAt = :at " +
            "where s.id = :id and s.status in :allowed",
    )
    fun markDelivered(
        @Param("id") id: Long,
        @Param("allowed") allowed: List<ShipmentStatus>,
        @Param("next") next: ShipmentStatus,
        @Param("at") at: Instant,
    ): Int

    /** LABEL_PENDING / LABEL_CREATED → CANCEL_PENDING。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next, s.cancelReason = :reason " +
            "where s.id = :id and s.status in :allowed",
    )
    fun markCancelPending(
        @Param("id") id: Long,
        @Param("allowed") allowed: List<ShipmentStatus>,
        @Param("next") next: ShipmentStatus,
        @Param("reason") reason: String,
    ): Int

    /** CANCEL_PENDING → CANCELLED。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next " +
            "where s.id = :id and s.status = :expected",
    )
    fun markCancelledFromPending(
        @Param("id") id: Long,
        @Param("expected") expected: ShipmentStatus,
        @Param("next") next: ShipmentStatus,
    ): Int

    /** MANUAL 直达：LABEL_PENDING / LABEL_CREATED → CANCELLED。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Shipment s set s.status = :next, s.cancelReason = :reason " +
            "where s.id = :id and s.status in :allowed",
    )
    fun markCancelledImmediate(
        @Param("id") id: Long,
        @Param("allowed") allowed: List<ShipmentStatus>,
        @Param("next") next: ShipmentStatus,
        @Param("reason") reason: String,
    ): Int
}

interface ShipmentRepositoryCustom {
    fun lockTrackingNumber(carrierCode: CarrierCode, trackingNoNormalized: String)
}

/**
 * Serializes tracking-number association before either a manual insert or a remote-label callback
 * can publish the number. PostgreSQL uses a transaction advisory lock. H2 has no equivalent, so
 * tests use a process-local lock that is released with the surrounding transaction.
 */
class ShipmentRepositoryCustomImpl(
    private val jdbcTemplate: JdbcTemplate,
) : ShipmentRepositoryCustom {
    override fun lockTrackingNumber(carrierCode: CarrierCode, trackingNoNormalized: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive())
        val key = "shipment-tracking:${carrierCode.name}:$trackingNoNormalized"
        val databaseProductName = jdbcTemplate.execute(ConnectionCallback { connection ->
            val productName = connection.metaData.databaseProductName
            if (productName == "PostgreSQL") {
                connection.prepareStatement("select pg_advisory_xact_lock(hashtextextended(?, 0))").use {
                    it.setString(1, key)
                    it.execute()
                }
            }
            productName
        })
        if (databaseProductName == "PostgreSQL") return
        check(databaseProductName == "H2")
        val lock = testLocks[Math.floorMod(key.hashCode(), testLocks.size)]
        lock.lock()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) = lock.unlock()
        })
    }

    private companion object {
        val testLocks = Array(256) { ReentrantLock() }
    }
}
