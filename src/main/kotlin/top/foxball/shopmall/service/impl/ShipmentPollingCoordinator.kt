package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.repository.ShipmentPollingRepository
import top.foxball.shopmall.repository.ShipmentRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class PollingShipment(
    val id: Long,
    val shipmentNo: String,
    val carrierCode: CarrierCode,
    val trackingNo: String,
    val shippedAt: Instant?,
)

@Service
class ShipmentPollingCoordinator(
    private val pollingRepository: ShipmentPollingRepository,
    private val shipmentRepository: ShipmentRepository,
    private val properties: LogisticsProperties,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun claim(owner: String): List<Long> {
        val now = clock.instant()
        return pollingRepository.claimDue(
            now = now,
            leaseOwner = owner,
            leaseUntil = now.plusSeconds(properties.pollLeaseSeconds),
            limit = 50,
        )
    }

    @Transactional(readOnly = true)
    fun load(id: Long, owner: String): PollingShipment? {
        val shipment = shipmentRepository.findById(id).orElse(null) ?: return null
        if (shipment.pollLeaseOwner != owner ||
            shipment.status !in ACTIVE_STATUSES ||
            shipment.pollLeaseUntil?.isAfter(clock.instant()) != true
        ) return null
        val trackingNo = shipment.trackingNo ?: return null
        return PollingShipment(
            id = id,
            shipmentNo = shipment.shipmentNo,
            carrierCode = shipment.carrierCode,
            trackingNo = trackingNo,
            shippedAt = shipment.shippedAt,
        )
    }

    @Transactional
    fun completeSuccess(id: Long, owner: String) {
        val shipment = shipmentRepository.findByIdForUpdate(id) ?: return
        if (shipment.pollLeaseOwner != owner) return
        shipment.consecutiveTrackFailures = 0
        shipment.lastTrackError = null
        shipment.nextTrackPollAt = if (shipment.status in ACTIVE_STATUSES) {
            clock.instant().plus(successDelay(shipment))
        } else {
            null
        }
        releaseLease(shipment)
    }

    @Transactional
    fun completeFailure(id: Long, owner: String, error: Throwable) {
        val shipment = shipmentRepository.findByIdForUpdate(id) ?: return
        if (shipment.pollLeaseOwner != owner) return
        if (shipment.status !in ACTIVE_STATUSES) {
            shipment.nextTrackPollAt = null
            releaseLease(shipment)
            return
        }
        shipment.consecutiveTrackFailures += 1
        shipment.lastTrackError = error.javaClass.simpleName.take(500)
        shipment.nextTrackPollAt = clock.instant().plus(failureDelay(shipment.consecutiveTrackFailures))
        // 达到阈值只告警一次并延长退避，不永久停止；超过阈值后继续退避重试。
        if (shipment.consecutiveTrackFailures == properties.trackMaxConsecutiveFailures) {
            log.warn(
                "Shipment {} (shipmentId={}, trackingNo={}) consecutiveTrackFailures={} reached threshold {}, backing off",
                shipment.shipmentNo,
                id,
                shipment.trackingNo,
                shipment.consecutiveTrackFailures,
                properties.trackMaxConsecutiveFailures,
            )
        }
        releaseLease(shipment)
    }

    @Transactional
    fun disable(id: Long, owner: String, reason: String) {
        val shipment = shipmentRepository.findByIdForUpdate(id) ?: return
        if (shipment.pollLeaseOwner != owner) return
        shipment.nextTrackPollAt = null
        if (shipment.status in ACTIVE_STATUSES) shipment.lastTrackError = reason.take(500)
        releaseLease(shipment)
    }

    private fun successDelay(shipment: Shipment): Duration {
        val ageDays = shipment.shippedAt
            ?.let { Duration.between(it, clock.instant()).toDays().coerceAtLeast(0) }
            ?: 0
        return exponentialDelay(ageDays.toInt())
    }

    private fun failureDelay(failures: Int): Duration = exponentialDelay(failures.coerceAtLeast(1))

    private fun exponentialDelay(exponent: Int): Duration {
        val multiplier = 1L shl exponent.coerceIn(0, 16)
        val seconds = (properties.pollInitialDelaySeconds * multiplier)
            .coerceAtMost(properties.pollMaxDelaySeconds)
        return Duration.ofSeconds(seconds)
    }

    private fun releaseLease(shipment: Shipment) {
        shipment.pollLeaseOwner = null
        shipment.pollLeaseUntil = null
    }

    private companion object {
        val ACTIVE_STATUSES = setOf(ShipmentStatus.IN_TRANSIT, ShipmentStatus.OUT_FOR_DELIVERY)
    }
}
