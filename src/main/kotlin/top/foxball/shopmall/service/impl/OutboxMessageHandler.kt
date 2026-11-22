package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.PlatformTransactionManager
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
    private val stripeService: StripeService,
    private val properties: OrderProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val mapper = JsonMapper()

    @Suppress("UNUSED_PARAMETER")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun handle(outboxId: Long, aggregateType: String, aggregateId: Long, eventType: String) {
        val storedEvent = transactions.execute {
            repository.findById(outboxId).orElse(null)
                ?.takeUnless { it.status == OutboxEvent.Status.ACKNOWLEDGED }
        } ?: return

        // Stream 仅提供外盒 ID；路由和负载始终取数据库中的事件。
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
                        val review = repository.lockById(outboxId) ?: return@executeWithoutResult
                        if (review.status == OutboxEvent.Status.ACKNOWLEDGED) return@executeWithoutResult
                        review.status = OutboxEvent.Status.NEEDS_REPLAY
                        review.nextAttemptAt = null
                        review.lastErrorCode = PaymentInventoryReview.ERROR_CODE
                    }
                    return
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
            "SHIPMENT" -> shipmentOutboxProcessor.handle(storedAggregateId, storedEvent.eventType)
        }

        transactions.executeWithoutResult {
            val event = repository.lockById(outboxId) ?: return@executeWithoutResult
            if (event.status == OutboxEvent.Status.ACKNOWLEDGED) return@executeWithoutResult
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
    fun recordFailure(outboxId: Long, errorCode: String? = null): Boolean {
        val event = repository.lockById(outboxId) ?: return false
        if (event.status == OutboxEvent.Status.ACKNOWLEDGED) return false
        event.attempts += 1
        event.lastErrorCode = errorCode?.take(64)
        val exhausted = event.attempts >= properties.outboxMaxAttempts
        event.status = if (exhausted) OutboxEvent.Status.NEEDS_REPLAY else OutboxEvent.Status.PENDING
        event.nextAttemptAt = if (exhausted) null else {
            clock.instant().plus(Duration.ofSeconds((1L shl event.attempts.coerceIn(0, 8)).coerceAtMost(300)))
        }
        return exhausted
    }
}
