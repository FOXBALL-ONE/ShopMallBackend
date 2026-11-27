package top.foxball.shopmall.service

import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.`when`
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.TrackSource
import top.foxball.shopmall.handler.CarrierException
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierCapabilities
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.service.impl.PollingShipment
import top.foxball.shopmall.service.impl.ShipmentPollingCoordinator
import top.foxball.shopmall.service.impl.ShipmentTrackingScheduler
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ShipmentTrackingSchedulerTest {
    private val coordinator = mock(ShipmentPollingCoordinator::class.java)
    private val registry = mock(CarrierRegistry::class.java)
    private val shipmentService = mock(ShipmentService::class.java)
    private val carrier = mock(Carrier::class.java)
    private val providerFailure = CarrierException("temporary provider failure")
    private var claimedOwner: String? = null
    private val scheduler = ShipmentTrackingScheduler(
        coordinator,
        registry,
        shipmentService,
        LogisticsProperties(),
        Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC),
    )

    init {
        doAnswer { invocation ->
            claimedOwner = invocation.getArgument(0)
            listOf(1L, 2L)
        }.`when`(coordinator).claim(org.mockito.ArgumentMatchers.anyString())
        `when`(registry.find(CarrierCode.FOUR_PX)).thenReturn(carrier)
        doReturn(CarrierCapabilities(true, true, true)).`when`(carrier).capabilities
        `when`(coordinator.load(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyString()))
            .thenReturn(shipment(1))
        `when`(coordinator.load(org.mockito.ArgumentMatchers.eq(2L), org.mockito.ArgumentMatchers.anyString()))
            .thenReturn(shipment(2))
        `when`(carrier.queryTracking("TRACK-1"))
            .thenThrow(providerFailure)
        `when`(carrier.queryTracking("TRACK-2")).thenReturn(emptyList())
    }

    @Test
    fun `failure for one shipment does not prevent processing later claimed shipment`() {
        scheduler.poll()

        val owner = requireNotNull(claimedOwner)
        verify(coordinator).claim(owner)
        verify(coordinator).completeFailure(1L, owner, providerFailure)
        verify(coordinator).completeSuccess(2L, owner)
    }

    private fun shipment(id: Long) = PollingShipment(
        id = id,
        shipmentNo = "SHP-$id",
        carrierCode = CarrierCode.FOUR_PX,
        trackingNo = "TRACK-$id",
        shippedAt = null,
    )
}
