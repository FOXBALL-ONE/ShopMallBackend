package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.OrderMailService
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.impl.ShipmentOutboxMarkers.LEASE_PREFIX
import top.foxball.shopmall.service.impl.ShipmentOutboxMarkers.RETRY_PREFIX
import top.foxball.shopmall.service.impl.ShipmentOutboxMarkers.SENT_PREFIX
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.stripe.StripeService
import java.time.Clock
import java.time.Duration

@Service
class OutboxMessageHandler(
    private val repository: OutboxEventRepository,
    private val orderRepository: OrderRepository,
    private val paymentService: OrderPaymentService,
    private val orderMailService: OrderMailService,
    private val shipmentOutboxProcessor: ShipmentOutboxProcessor,
    private val shipmentDispatchNotification: ShipmentDispatchNotification,
    private val stripeService: StripeService,
    private val properties: OrderProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val mapper = JsonMapper()

    @Suppress("UNUSED_PARAMETER")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun handle(
        outboxId: Long,
        aggregateType: String,
        aggregateId: Long,
        eventType: String,
        deliveryToken: String? = null,
    ): Boolean {
        val decision = try {
            transactions.execute {
                // The relay holds this same lock until its SENT state and stream record ID commit.
                val event = repository.lockById(outboxId)
                    ?: return@execute DeliveryDecision(acknowledgeStream = true, task = null)
                when {
                    event.status == OutboxEvent.Status.ACKNOWLEDGED ->
                        DeliveryDecision(acknowledgeStream = true, task = null)
                    event.aggregateType == "SHIPMENT" -> claimShipmentDelivery(event, deliveryToken)
                    else -> DeliveryDecision(acknowledgeStream = true, task = event.toDeliveryTask())
                }
            }
        } catch (ex: Exception) {
            throw OutboxClaimFailure(ex)
        } ?: return false

        if (!decision.acknowledgeStream) return false
        val task = decision.task ?: return true
        val shouldAcknowledge = try {
            dispatch(task)
        } catch (ex: Exception) {
            val leaseMarker = task.shipmentLeaseMarker
            if (leaseMarker != null) throw ShipmentDeliveryFailure(leaseMarker, ex)
            throw ex
        }
        if (shouldAcknowledge) {
            try {
                acknowledge(task)
            } catch (ex: Exception) {
                if (task.shipmentLeaseMarker != null) throw OutboxClaimFailure(ex)
                throw ex
            }
        }
        return true
    }

    private fun dispatch(storedEvent: DeliveryTask): Boolean {
        val storedAggregateId = storedEvent.aggregateId
        when (storedEvent.aggregateType) {
            "ORDER" -> when (storedEvent.eventType) {
                "PAID" -> {
                    val order = orderRepository.findById(storedAggregateId).orElseThrow {
                        IllegalStateException("Cannot send payment confirmation for missing order $storedAggregateId")
                    }
                    val paymentIntentId = order.paymentIntentId ?: order.stripeCheckoutSessionId?.let { sessionId ->
                        stripeService.retrieveCheckoutSession(sessionId).paymentIntentId?.also { resolvedPaymentIntentId ->
                            transactions.executeWithoutResult {
                                orderRepository.attachPaymentIntentToStripeCheckoutSession(
                                    sessionId,
                                    resolvedPaymentIntentId,
                                )
                            }
                        }
                    }
                    orderMailService.sendPaymentConfirmation(
                        storedAggregateId,
                        paymentIntentId?.let(stripeService::retrievePaymentReceiptUrl),
                    )
                }
                "PAYMENT_RECONCILE" -> paymentService.reconcilePayment(storedAggregateId)
                "PAYMENT_CANCEL_OR_REFUND" -> paymentService.reconcileCancellation(storedAggregateId)
                "PAYMENT_CONFLICT_REFUND" -> paymentService.reconcileConflictRefund(
                    storedAggregateId, refundAttemptKey(storedEvent.payload),
                )
                "PAYMENT_REFUND_REQUESTED" -> paymentService.reconcileRequestedRefund(
                    storedAggregateId, refundAttemptKey(storedEvent.payload),
                )
                PaymentInventoryReview.EVENT_TYPE -> {
                    transactions.executeWithoutResult {
                        val review = repository.lockById(storedEvent.id) ?: return@executeWithoutResult
                        if (review.status == OutboxEvent.Status.ACKNOWLEDGED) return@executeWithoutResult
                        review.status = OutboxEvent.Status.NEEDS_REPLAY
                        review.nextAttemptAt = null
                        review.lastErrorCode = PaymentInventoryReview.ERROR_CODE
                    }
                    return false
                }
                "REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED" -> {
                    val notice = PaymentRefundNoticeCodec.decode(storedEvent.payload)
                    require(notice.orderId == storedAggregateId) {
                        "Refund notice orderId does not match the outbox aggregate"
                    }
                    if (storedEvent.eventType == "REFUND_CONFIRMED") {
                        require(notice.refund.status == PaymentRefundStatus.SUCCEEDED) {
                            "Refund confirmation requires a succeeded refund"
                        }
                        orderMailService.sendRefundConfirmation(notice)
                    } else {
                        orderMailService.sendRefundRequested(notice)
                    }
                }
            }
            "PAYMENT" -> when (storedEvent.eventType) {
                "STRIPE_WEBHOOK" -> {
                    val payload = mapper.readTree(storedEvent.payload)
                    require(payload.isObject) { "Stripe webhook outbox payload must be an object" }
                    val stripeEventId = requireNotNull(payload.get("stripeEventId")) {
                        "Stripe webhook outbox payload requires stripeEventId"
                    }
                    require(stripeEventId.isString && stripeEventId.asString().isNotBlank()) {
                        "Stripe webhook outbox stripeEventId must be a nonblank string"
                    }
                    paymentService.processWebhookEvent(stripeEventId.asString())
                }
            }
            "SHIPMENT" -> when (storedEvent.eventType) {
                "SHIPMENT_DISPATCHED" -> shipmentDispatchNotification.send(storedAggregateId)
                else -> shipmentOutboxProcessor.handle(storedAggregateId, storedEvent.eventType)
            }
        }
        return true
    }

    private fun claimShipmentDelivery(event: OutboxEvent, deliveryToken: String?): DeliveryDecision {
        if (event.status == OutboxEvent.Status.NEEDS_REPLAY || event.status == OutboxEvent.Status.DEAD) {
            return DeliveryDecision(acknowledgeStream = true, task = null)
        }
        val recordId = deliveryToken ?: return DeliveryDecision(acknowledgeStream = false, task = null)
        val incomingId = recordId.toStreamRecordId()
            ?: return DeliveryDecision(acknowledgeStream = false, task = null)
        val marker = event.lastErrorCode
        if (event.status == OutboxEvent.Status.PENDING) {
            // A failed, committed attempt may be XACKed. An uncommitted XADD has no such marker.
            return DeliveryDecision(acknowledgeStream = marker?.startsWith("$RETRY_PREFIX$recordId:") == true, task = null)
        }
        val leaseMarker = ShipmentOutboxLease(recordId)
        if (marker == leaseMarker.value) {
            return DeliveryDecision(acknowledgeStream = false, task = null)
        }
        if (event.status != OutboxEvent.Status.SENT || marker != "$SENT_PREFIX$recordId") {
            val committedId = when {
                marker?.startsWith(SENT_PREFIX) == true -> marker.removePrefix(SENT_PREFIX)
                marker?.startsWith(LEASE_PREFIX) == true -> marker.removePrefix(LEASE_PREFIX)
                else -> null
            }?.toStreamRecordId()
            // A newer XADD may have survived a database rollback, so only XACK a known older record.
            return DeliveryDecision(
                acknowledgeStream = committedId != null && incomingId < committedId,
                task = null,
            )
        }

        require(leaseMarker.value.length < MAX_ERROR_CODE_LENGTH) { "Shipment delivery token is too long" }
        event.lastErrorCode = leaseMarker.value
        event.nextAttemptAt = clock.instant().plusSeconds(properties.outboxAckSlaSeconds.coerceAtLeast(1))
        return DeliveryDecision(
            acknowledgeStream = true,
            task = event.toDeliveryTask(leaseMarker),
        )
    }

    private fun String.toStreamRecordId(): StreamRecordId? {
        if (!STREAM_ID_PATTERN.matches(this)) return null
        val millis = substringBefore('-').toULongOrNull() ?: return null
        val sequence = substringAfter('-').toULongOrNull() ?: return null
        return StreamRecordId(millis, sequence)
    }

    private fun OutboxEvent.toDeliveryTask(leaseMarker: ShipmentOutboxLease? = null) = DeliveryTask(
        id = requireNotNull(id),
        aggregateType = aggregateType,
        aggregateId = aggregateId,
        eventType = eventType,
        payload = payload,
        shipmentLeaseMarker = leaseMarker,
    )

    private fun acknowledge(task: DeliveryTask) {
        transactions.executeWithoutResult {
            val event = repository.lockById(task.id) ?: return@executeWithoutResult
            if (event.status == OutboxEvent.Status.ACKNOWLEDGED) return@executeWithoutResult
            val leaseMarker = task.shipmentLeaseMarker
            if (leaseMarker != null &&
                (event.status != OutboxEvent.Status.SENT || event.lastErrorCode != leaseMarker.value)
            ) {
                return@executeWithoutResult
            }
            event.status = OutboxEvent.Status.ACKNOWLEDGED
            event.acknowledgedAt = clock.instant()
            event.nextAttemptAt = null
            event.lastErrorCode = null
        }
    }

    private fun refundAttemptKey(payload: String): String? {
        if (payload.isBlank()) return null
        val event = mapper.readTree(payload)
        require(event.isObject) { "Refund task payload must be an object" }
        val key = event.get("refundAttemptKey") ?: return null
        if (key.isNull) return null
        require(key.isString && key.asString().isNotBlank()) { "Refund task attempt key must be a nonblank string" }
        return key.asString()
    }

    @Transactional
    fun recordFailure(
        outboxId: Long,
        errorCode: String? = null,
        shipmentLeaseMarker: ShipmentOutboxLease? = null,
    ): Boolean {
        val event = repository.lockById(outboxId) ?: return false
        if (event.status == OutboxEvent.Status.ACKNOWLEDGED) return false
        if (event.aggregateType == "SHIPMENT") {
            if (shipmentLeaseMarker == null || event.status != OutboxEvent.Status.SENT ||
                event.lastErrorCode != shipmentLeaseMarker.value
            ) {
                return false
            }
        } else if (shipmentLeaseMarker != null) {
            return false
        }
        event.attempts += 1
        val exhausted = event.attempts >= properties.outboxMaxAttempts
        event.status = if (exhausted) OutboxEvent.Status.NEEDS_REPLAY else OutboxEvent.Status.PENDING
        val safeErrorCode = errorCode?.take(MAX_ERROR_CODE_LENGTH)
        event.lastErrorCode = if (exhausted || shipmentLeaseMarker == null) {
            safeErrorCode
        } else {
            val retryPrefix = "$RETRY_PREFIX${shipmentLeaseMarker.recordId}:"
            retryPrefix + (safeErrorCode ?: "OUTBOX_CONSUMER_FAILED").take(MAX_ERROR_CODE_LENGTH - retryPrefix.length)
        }
        event.nextAttemptAt = if (exhausted) null else {
            clock.instant().plus(Duration.ofSeconds((1L shl event.attempts.coerceIn(0, 8)).coerceAtMost(300)))
        }
        return exhausted
    }

    private data class DeliveryDecision(
        val acknowledgeStream: Boolean,
        val task: DeliveryTask?,
    )

    private data class DeliveryTask(
        val id: Long,
        val aggregateType: String,
        val aggregateId: Long,
        val eventType: String,
        val payload: String,
        val shipmentLeaseMarker: ShipmentOutboxLease?,
    )

    private data class StreamRecordId(val millis: ULong, val sequence: ULong) : Comparable<StreamRecordId> {
        override fun compareTo(other: StreamRecordId): Int =
            compareValuesBy(this, other, StreamRecordId::millis, StreamRecordId::sequence)
    }

    companion object {
        private const val MAX_ERROR_CODE_LENGTH = 64
        private val STREAM_ID_PATTERN = Regex("[0-9]+-[0-9]+")
    }
}

internal object ShipmentOutboxMarkers {
    const val SENT_PREFIX = "OUTBOX_SENT:"
    const val LEASE_PREFIX = "OUTBOX_LEASE:"
    const val RETRY_PREFIX = "OUTBOX_RETRY:"
}

data class ShipmentOutboxLease(val recordId: String) {
    internal val value: String get() = "$LEASE_PREFIX$recordId"
}

internal class OutboxClaimFailure(cause: Throwable) : RuntimeException(cause)

internal class ShipmentDeliveryFailure(
    val leaseMarker: ShipmentOutboxLease,
    cause: Exception,
) : RuntimeException(cause)
