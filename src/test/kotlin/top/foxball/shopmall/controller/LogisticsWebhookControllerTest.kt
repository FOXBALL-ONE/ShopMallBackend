package top.foxball.shopmall.controller

import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.http.HttpStatus
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.NormalizedTrackingStatus
import top.foxball.shopmall.entity.jdbc.TrackSource
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierCapabilities
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.logistics.CancelLabelRequest
import top.foxball.shopmall.logistics.CancelLabelResult
import top.foxball.shopmall.logistics.LabelRequest
import top.foxball.shopmall.logistics.LabelResponse
import top.foxball.shopmall.logistics.TrackingEvent
import top.foxball.shopmall.service.ShipmentService
import top.foxball.shopmall.service.TrackingAssociationPendingException
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.Instant
import kotlin.test.assertEquals

class LogisticsWebhookControllerTest {
    private val carrierRegistry = mock(CarrierRegistry::class.java)
    private val shipmentService = mock(ShipmentService::class.java)
    private val carrier = TestCarrier()
    private var parsedEvents: List<TrackingEvent> = emptyList()
    private val controller = LogisticsWebhookController(
        carrierRegistry,
        shipmentService,
        LogisticsProperties(),
        ResponseBuilder(),
    )

    init {
        `when`(carrierRegistry.find(CarrierCode.FOUR_PX)).thenReturn(carrier)
    }

    @Test
    fun `pending tracking association requests provider retry after processing whole batch`() {
        val first = event("event-1")
        val pending = event("event-2")
        val last = event("event-3")
        parsedEvents = listOf(first, pending, last)
        org.mockito.Mockito.doThrow(TrackingAssociationPendingException::class.java)
            .`when`(shipmentService).handleTrackingEvent(CarrierCode.FOUR_PX, pending, TrackSource.WEBHOOK)

        val response = controller.webhook("4px", request())

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.statusCode)
        verify(shipmentService).handleTrackingEvent(CarrierCode.FOUR_PX, first, TrackSource.WEBHOOK)
        verify(shipmentService).handleTrackingEvent(CarrierCode.FOUR_PX, pending, TrackSource.WEBHOOK)
        verify(shipmentService).handleTrackingEvent(CarrierCode.FOUR_PX, last, TrackSource.WEBHOOK)
    }

    @Test
    fun `unrelated service failure retains existing provider error behavior`() {
        val event = event("event-1")
        parsedEvents = listOf(event)
        org.mockito.Mockito.doThrow(IllegalStateException("processing failed"))
            .`when`(shipmentService).handleTrackingEvent(CarrierCode.FOUR_PX, event, TrackSource.WEBHOOK)

        kotlin.test.assertFailsWith<IllegalStateException> {
            controller.webhook("4px", request())
        }
    }

    private fun request() = MockHttpServletRequest().apply {
        setContent(byteArrayOf())
    }

    private fun event(id: String) = TrackingEvent(
        trackingNo = "TRACK-1",
        carrierEventId = id,
        statusCode = "IN_TRANSIT",
        normalizedStatus = NormalizedTrackingStatus.IN_TRANSIT,
        location = null,
        description = null,
        occurredAt = Instant.parse("2026-11-27T00:00:00Z"),
        raw = null,
    )

    private inner class TestCarrier : Carrier {
        override val code = CarrierCode.FOUR_PX
        override val capabilities = CarrierCapabilities(remoteLabel = true, webhook = true, polling = true)

        override fun createLabel(request: LabelRequest) =
            LabelResponse(labelUrl = null, trackingNo = request.requestedTrackingNo ?: "TRACK-1")

        override fun cancelLabel(request: CancelLabelRequest) = CancelLabelResult.CANCELLED_OR_NOT_FOUND

        override fun queryTracking(trackingNo: String): List<TrackingEvent> = emptyList()

        override fun parseWebhook(payload: ByteArray, headers: Map<String, List<String>>): List<TrackingEvent> = parsedEvents

        override fun normalizeTrackingNo(trackingNo: String): String = trackingNo.trim().uppercase()

        override fun trackingUrl(trackingNo: String): String? = null
    }
}
