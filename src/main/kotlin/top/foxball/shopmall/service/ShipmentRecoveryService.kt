package top.foxball.shopmall.service

import top.foxball.shopmall.entity.jdbc.OutboxEvent

/** 运单异步任务的管理员查看与恢复结果。 */
data class ShipmentRecoveryStatus(
    val retryable: Boolean,
    val taskStatus: OutboxEvent.Status?,
    val lastErrorCode: String?,
    val taskType: String?,
    val mailReviewTaskIds: List<Long> = emptyList(),
)

interface ShipmentRecoveryService {
    fun get(adminId: Long, shipmentNo: String): ShipmentRecoveryStatus

    fun retry(adminId: Long, shipmentNo: String, reason: String): ShipmentRecoveryStatus
}
