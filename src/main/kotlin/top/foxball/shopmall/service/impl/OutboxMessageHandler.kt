package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.mail.MailAuthenticationException
import org.springframework.mail.MailSendException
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
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.InvalidRefundNoticeSnapshotException
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.impl.OutboxDeliveryMarkers.LEASE_PREFIX
import top.foxball.shopmall.service.impl.OutboxDeliveryMarkers.RETRY_PREFIX
import top.foxball.shopmall.service.impl.OutboxDeliveryMarkers.SENT_PREFIX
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
                claimDelivery(event, deliveryToken)
            }
        } catch (ex: Exception) {
            throw OutboxClaimFailure(ex)
        } ?: return false

        if (!decision.acknowledgeStream) return false
        val task = decision.task ?: return true
        if (task.isEmail) {
            val send = try {
                val attemptId = OutboxMailReview.attemptId(task.id, task.lease.recordId)
                when (task.eventType) {
                    "PAID" -> orderMailService.preparePaymentConfirmation(
                        task.aggregateId, paymentReceiptUrl(task.aggregateId), attemptId,
                    )
                    "REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED" -> {
                        val notice = PaymentRefundNoticeCodec.decodeForDelivery(task.payload, task.aggregateId, task.eventType)
                        if (task.eventType == "REFUND_CONFIRMED") {
                            orderMailService.prepareRefundConfirmation(notice, attemptId)
                        } else {
                            orderMailService.prepareRefundRequested(notice, attemptId)
                        }
                    }
                    else -> shipmentDispatchNotification.prepare(task.aggregateId, attemptId)
                }
            } catch (_: InvalidRefundNoticeSnapshotException) {
                try {
                    transactions.executeWithoutResult {
                        val event = repository.lockById(task.id) ?: return@executeWithoutResult
                        if (task.lease.owns(event)) event.parkMail(PaymentRefundNoticeCodec.UNRECOVERABLE_ERROR_CODE)
                    }
                } catch (ex: Exception) {
                    throw OutboxClaimFailure(ex)
                }
                return true
            } catch (ex: Exception) {
                throw OutboxDeliveryFailure(task.lease, ex)
            }
            try {
                if (send == null) {
                    acknowledge(task)
                    return true
                }
                val attemptMarker = OutboxMailReview.ATTEMPT_PREFIX + task.lease.recordId
                val started = transactions.execute {
                    val event = repository.lockById(task.id) ?: return@execute false
                    if (!task.lease.owns(event)) return@execute false
                    event.lastErrorCode = attemptMarker
                    event.nextAttemptAt = clock.instant().plusSeconds(properties.outboxAckSlaSeconds.coerceAtLeast(1))
                    true
                } == true
                if (started) {
                    // The marker must commit before entering transport. Keep the row locked while
                    // sending so expiry cannot hand review to an operator during normal transport.
                    val beforeSendFailure = transactions.execute {
                        val event = repository.lockById(task.id) ?: return@execute null
                        if (event.status != OutboxEvent.Status.SENT || event.lastErrorCode != attemptMarker) {
                            return@execute null
                        }
                        try {
                            send()
                        } catch (ex: Exception) {
                            // The single-message Spring sender reports connect failures with the same
                            // cause for the unsent message. Send and connection-close failures differ.
                            if (ex is MailAuthenticationException || (ex is MailSendException &&
                                    ex.cause != null && ex.failedMessages.values.singleOrNull() === ex.cause)
                            ) {
                                event.lastErrorCode = task.lease.value
                                return@execute ex
                            }
                            logger.warn("Outbox mail attempt {}/{} needs review ({})", task.id, task.lease.recordId, ex.javaClass.simpleName)
                            event.parkMail(OutboxMailReview.UNCERTAIN_PREFIX + task.lease.recordId)
                            return@execute null
                        }
                        event.acknowledgeDelivery()
                        null
                    }
                    if (beforeSendFailure != null) throw OutboxDeliveryFailure(task.lease, beforeSendFailure)
                }
            } catch (ex: OutboxDeliveryFailure) {
                throw ex
            } catch (ex: Exception) {
                // A failed commit can leave the durable attempt marker behind for the relay.
                throw OutboxClaimFailure(ex)
            }
            return true
        }
        val shouldAcknowledge = try {
            dispatch(task)
        } catch (ex: Exception) {
            throw OutboxDeliveryFailure(task.lease, ex)
        }
        if (shouldAcknowledge) {
            try {
                acknowledge(task)
            } catch (ex: Exception) {
                throw OutboxClaimFailure(ex)
            }
        }
        return true
    }

    private fun paymentReceiptUrl(orderId: Long): String? {
        val order = orderRepository.findById(orderId).orElseThrow {
            IllegalStateException("Cannot send payment confirmation for missing order $orderId")
        }
        val paymentIntentId = order.paymentIntentId ?: order.stripeCheckoutSessionId?.let { sessionId ->
            stripeService.retrieveCheckoutSession(sessionId).paymentIntentId?.also { resolvedPaymentIntentId ->
                transactions.executeWithoutResult {
                    orderRepository.attachPaymentIntentToStripeCheckoutSession(sessionId, resolvedPaymentIntentId)
                }
            }
        }
        return paymentIntentId?.let(stripeService::retrievePaymentReceiptUrl)
    }

    private fun dispatch(storedEvent: DeliveryTask): Boolean {
        val storedAggregateId = storedEvent.aggregateId
        when (storedEvent.aggregateType) {
            "ORDER" -> when (storedEvent.eventType) {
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
                        if (!storedEvent.lease.owns(review)) return@executeWithoutResult
                        review.status = OutboxEvent.Status.NEEDS_REPLAY
                        review.nextAttemptAt = null
                        review.lastErrorCode = PaymentInventoryReview.ERROR_CODE
                    }
                    return false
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
            "SHIPMENT" -> shipmentOutboxProcessor.handle(storedAggregateId, storedEvent.eventType)
        }
        return true
    }

    private fun claimDelivery(event: OutboxEvent, deliveryToken: String?): DeliveryDecision {
        if (event.status == OutboxEvent.Status.ACKNOWLEDGED ||
            event.status == OutboxEvent.Status.NEEDS_REPLAY || event.status == OutboxEvent.Status.DEAD
        ) {
            return DeliveryDecision(acknowledgeStream = true, task = null)
        }
        val recordId = deliveryToken ?: return DeliveryDecision(acknowledgeStream = false, task = null)
        val incomingId = recordId.toStreamRecordId()
            ?: return DeliveryDecision(acknowledgeStream = false, task = null)
        val marker = event.lastErrorCode
        if (event.status == OutboxEvent.Status.PENDING) {
            val failedId = marker?.takeIf { it.startsWith(RETRY_PREFIX) }
                ?.removePrefix(RETRY_PREFIX)?.substringBefore(':')?.toStreamRecordId()
            // Only acknowledge deliveries already superseded by a committed failure.
            return DeliveryDecision(acknowledgeStream = failedId != null && incomingId <= failedId, task = null)
        }
        val isMail = OutboxMailReview.isMail(event.aggregateType, event.eventType)
        val lease = OutboxDeliveryLease(recordId, mailPreparation = isMail)
        if (marker == lease.value) {
            return DeliveryDecision(acknowledgeStream = false, task = null)
        }
        if (event.status != OutboxEvent.Status.SENT || marker != "$SENT_PREFIX$recordId") {
            val committedId = when {
                marker?.startsWith(SENT_PREFIX) == true -> marker.removePrefix(SENT_PREFIX)
                marker?.startsWith(LEASE_PREFIX) == true -> marker.removePrefix(LEASE_PREFIX)
                marker?.startsWith(OutboxMailReview.PREPARATION_PREFIX) == true ->
                    marker.removePrefix(OutboxMailReview.PREPARATION_PREFIX)
                marker?.startsWith(OutboxMailReview.ATTEMPT_PREFIX) == true ->
                    marker.removePrefix(OutboxMailReview.ATTEMPT_PREFIX)
                else -> null
            }?.toStreamRecordId()
            // A newer XADD may have survived a database rollback, so only XACK a known older record.
            return DeliveryDecision(
                acknowledgeStream = committedId != null && incomingId < committedId,
                task = null,
            )
        }

        require(lease.value.length < MAX_ERROR_CODE_LENGTH) { "Outbox delivery token is too long" }
        event.lastErrorCode = lease.value
        event.nextAttemptAt = clock.instant().plusSeconds(properties.outboxAckSlaSeconds.coerceAtLeast(1))
        return DeliveryDecision(
            acknowledgeStream = true,
            task = DeliveryTask(requireNotNull(event.id), event.aggregateType, event.aggregateId, event.eventType, event.payload, lease),
        )
    }

    private fun String.toStreamRecordId(): StreamRecordId? {
        if (!STREAM_ID_PATTERN.matches(this)) return null
        val millis = substringBefore('-').toULongOrNull() ?: return null
        val sequence = substringAfter('-').toULongOrNull() ?: return null
        return StreamRecordId(millis, sequence)
    }

    private fun acknowledge(task: DeliveryTask) {
        transactions.executeWithoutResult {
            val event = repository.lockById(task.id) ?: return@executeWithoutResult
            if (!task.lease.owns(event)) return@executeWithoutResult
            event.acknowledgeDelivery()
        }
    }

    private fun OutboxEvent.acknowledgeDelivery() {
        status = OutboxEvent.Status.ACKNOWLEDGED
        acknowledgedAt = clock.instant()
        nextAttemptAt = null
        lastErrorCode = null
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
        lease: OutboxDeliveryLease? = null,
    ): Boolean {
        val event = repository.lockById(outboxId) ?: return false
        if (lease == null || !lease.owns(event)) return false
        event.attempts += 1
        val exhausted = event.attempts >= properties.outboxMaxAttempts
        event.status = if (exhausted) OutboxEvent.Status.NEEDS_REPLAY else OutboxEvent.Status.PENDING
        val safeErrorCode = if (lease.mailPreparation) OutboxMailReview.PREPARATION_ERROR else {
            errorCode?.take(MAX_ERROR_CODE_LENGTH)
        }
        event.lastErrorCode = if (exhausted) {
            safeErrorCode
        } else {
            val retryPrefix = "$RETRY_PREFIX${lease.recordId}:"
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
        val lease: OutboxDeliveryLease,
    ) {
        val isEmail: Boolean get() = lease.mailPreparation
    }

    private data class StreamRecordId(val millis: ULong, val sequence: ULong) : Comparable<StreamRecordId> {
        override fun compareTo(other: StreamRecordId): Int =
            compareValuesBy(this, other, StreamRecordId::millis, StreamRecordId::sequence)
    }

    companion object {
        private const val MAX_ERROR_CODE_LENGTH = 64
        private val STREAM_ID_PATTERN = Regex("[0-9]+-[0-9]+")
        private val logger = LoggerFactory.getLogger(OutboxMessageHandler::class.java)
    }
}

internal object OutboxDeliveryMarkers {
    const val SENT_PREFIX = "OUTBOX_SENT:"
    const val LEASE_PREFIX = "OUTBOX_LEASE:"
    const val RETRY_PREFIX = "OUTBOX_RETRY:"

    fun publicErrorCode(code: String?): String? = when {
        code == null -> null
        code.startsWith(SENT_PREFIX) || code.startsWith(LEASE_PREFIX) ||
            code.startsWith(OutboxMailReview.PREPARATION_PREFIX) || code.startsWith(OutboxMailReview.ATTEMPT_PREFIX) -> null
        code.startsWith(OutboxMailReview.UNCERTAIN_PREFIX) -> OutboxMailReview.UNCERTAIN_ERROR
        code.startsWith(RETRY_PREFIX) -> code.removePrefix(RETRY_PREFIX).substringAfter(':', "").ifBlank { null }
        else -> code
    }
}

data class OutboxDeliveryLease(val recordId: String, internal val mailPreparation: Boolean = false) {
    internal val value: String
        get() = (if (mailPreparation) OutboxMailReview.PREPARATION_PREFIX else LEASE_PREFIX) + recordId

    internal fun owns(event: OutboxEvent): Boolean =
        event.status == OutboxEvent.Status.SENT && event.lastErrorCode == value
}

internal class OutboxClaimFailure(cause: Throwable) : RuntimeException(cause)

internal class OutboxDeliveryFailure(
    val lease: OutboxDeliveryLease,
    cause: Exception,
) : RuntimeException(cause)

internal fun OutboxEvent.parkMail(errorCode: String) {
    status = OutboxEvent.Status.NEEDS_REPLAY
    lastErrorCode = errorCode
    nextAttemptAt = null
}
