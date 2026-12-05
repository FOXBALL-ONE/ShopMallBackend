package top.foxball.shopmall.service.impl

import com.stripe.model.Dispute
import com.stripe.model.Event
import com.stripe.model.Refund
import com.stripe.model.checkout.Session
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.entity.jdbc.hasRefundHistory
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.AdminOrderPaymentView
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.OrderRefundDetailView
import top.foxball.shopmall.service.OrderRefundStatusView
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderException
import top.foxball.shopmall.service.payMent.PaymentQueryRequest
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.stripe.StripeRefundDetails
import top.foxball.shopmall.service.payMent.stripe.StripeService
import top.foxball.shopmall.service.payMent.stripe.StripeDisputeService
import top.foxball.shopmall.shared.PaymentIntentCoordinator
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime

import top.foxball.shopmall.service.PaymentRefundNotice
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.PaymentSettlementEvidence
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.PaymentTransaction
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import top.foxball.shopmall.service.payMent.stripe.toPaymentRefund
import top.foxball.shopmall.shared.PaymentOperationBusyException
import tools.jackson.databind.json.JsonMapper

/** 网络调用不占用数据库事务；每次提交前以订单行锁和支付版本校验查询快照。 */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderPaymentServiceImpl(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val webhookEventRepository: StripeWebhookEventRepository,
    private val outboxEventRepository: OutboxEventRepository,
    private val eventPublisher: DomainEventPublisher,
    private val paymentIntentCoordinator: PaymentIntentCoordinator,
    private val adminAccessService: AdminAccessService,
    private val stripeService: StripeService,
    private val stripeDisputeService: StripeDisputeService,
    private val paymentInventoryService: PaymentInventoryService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    private val alipayOrders: AlipayOrderPaymentService? = null,
) : OrderPaymentService {
    private val transactions = TransactionTemplate(transactionManager)

    /** 验签在控制器完成；资源标识和待处理任务在同一短事务可靠落库。 */
    @Transactional
    override fun handleWebhookEvent(event: Event) {
        if (webhookEventRepository.claim(event.id, event.type) == 0) return
        val record = webhookEventRepository.findById(event.id).orElseThrow()
        if (event.type !in SUPPORTED_EVENTS) {
            record.processedAt = LocalDateTime.now(clock)
            return
        }
        val resource = event.dataObjectDeserializer.getObject().orElse(null)
            ?: throw IllegalStateException("Stripe event cannot be deserialized with the configured API version")
        when (resource) {
            is Session -> {
                record.resourceId = requireNotNull(resource.id)
                record.paymentIntentId = resource.paymentIntent
            }
            is Refund -> {
                record.resourceId = requireNotNull(resource.id)
                record.paymentIntentId = requireNotNull(resource.paymentIntent)
            }
            is Dispute -> {
                record.resourceId = requireNotNull(resource.id)
                record.paymentIntentId = resource.paymentIntent
                if (record.paymentIntentId == null) {
                    // 旧争议资源可能仅带 Charge，交由异步任务解析。
                    val chargeId = requireNotNull(resource.charge)
                    record.paymentIntentId = chargeId
                }
            }
            else -> throw IllegalStateException("Unsupported Stripe event resource")
        }
        val completedAt = event.created?.takeIf {
            event.type == "checkout.session.completed" && resource is Session && resource.status == "complete"
        }
        val paidAt = event.created?.takeIf {
            event.type in PAID_CHECKOUT_EVENTS && resource is Session &&
                resource.status == "complete" && resource.paymentStatus == "paid"
        }
        val orderId = if ((completedAt != null || paidAt != null) && resource is Session) {
            orderRepository.findByStripeCheckoutSessionId(resource.id)?.id
                ?: resource.metadata?.get("orderNo")?.let(orderRepository::findByOrderNo)?.id
        } else null
        val payload = if (orderId == null) mapOf("stripeEventId" to event.id) else mapOf(
            "stripeEventId" to event.id, "checkoutSessionId" to record.resourceId, "checkoutCompletedAt" to completedAt,
            "checkoutPaidAt" to paidAt,
        )
        eventPublisher.publishInTx("PAYMENT", orderId ?: 0, "STRIPE_WEBHOOK", mapper.writeValueAsString(payload))
    }

    override fun processWebhookEvent(eventId: String) {
        val event = transactions.execute {
            webhookEventRepository.findById(eventId).orElse(null)?.takeIf { it.processedAt == null }
        } ?: return
        if (event.eventType in PaymentDisputeCase.webhookEventTypes) {
            processDispute(event)
            return
        }
        if (event.eventType.startsWith("checkout.session.")) {
            val snapshot = transactions.execute {
                orderRepository.findByStripeCheckoutSessionId(requireNotNull(event.resourceId))?.let(::snapshot)
            } ?: throw IllegalStateException("Checkout event has not yet been bound to an order")
            val observation = observePayment(
                snapshot,
                completedEventId = eventId.takeIf { event.eventType == "checkout.session.completed" },
                paidEventId = eventId.takeIf { event.eventType in PAID_CHECKOUT_EVENTS },
            )
            transactions.executeWithoutResult {
                val record = webhookEventRepository.lockByEventId(eventId) ?: error("Missing Stripe event")
                if (record.processedAt != null) return@executeWithoutResult
                val order = lockCurrent(snapshot)
                applyPayment(order, observation, event.eventType)
                finishObservation(order)
                record.processedAt = LocalDateTime.now(clock)
                // SKU accounting may clear the persistence context.
                webhookEventRepository.save(record)
            }
        } else {
            val snapshot = transactions.execute {
                orderRepository.findByPaymentIntentId(requireNotNull(event.paymentIntentId))?.let(::snapshot)
            } ?: throw IllegalStateException("Refund event has not yet been bound to an order")
            val paymentIntentId = requireNotNull(snapshot.paymentIntentId)
            val observation = if (snapshot.status == OrderStatus.PENDING_PAYMENT) observePayment(snapshot) else null
            if (observation != null) requireCapturedAmount(observation.payment, snapshot.totalAmount, snapshot.currency)
            val refunds = observation?.refunds ?: stripeService.listPaymentRefunds(paymentIntentId)
            check(refunds.any { it.refund.providerRefundId == event.resourceId }) { "Stripe refund is not yet queryable" }
            transactions.executeWithoutResult {
                val record = webhookEventRepository.lockByEventId(eventId) ?: error("Missing Stripe event")
                if (record.processedAt != null) return@executeWithoutResult
                val order = lockCurrent(snapshot)
                if (observation?.checkoutCompletedLate == true) {
                    cancelExpiredPendingOrder(order, LATE_CHECKOUT_REASON)
                    markPaid(order, paymentIntentId, observation.capturedAt)
                }
                if (observation != null && order.status == OrderStatus.PENDING_PAYMENT &&
                    refunds.filter { it.refund.status == PaymentRefundStatus.SUCCEEDED }
                        .sumOf { it.refund.amount.value }.compareTo(order.totalAmount) == 0
                ) {
                    PaymentSettlementEvidence.recordReceipt(
                        outboxEventRepository, order, paymentIntentId, observation.capturedAt, clock.instant(),
                    )
                }
                synchronizeRefunds(order, refunds)
                finishObservation(order)
                record.processedAt = LocalDateTime.now(clock)
                webhookEventRepository.save(record)
            }
        }
    }

    override fun queryAdminPaymentStatus(adminId: Long, orderNo: String): AdminOrderPaymentView {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        if (order.effectivePaymentProvider == "alipay") return requireNotNull(alipayOrders).queryPayment(order, synchronize = false)
        val snapshot = snapshot(order)
        val observation = observePayment(snapshot, enforceCheckoutDeadline = false)
        return paymentView(snapshot, observation)
    }

    override fun reconcileAdminPayment(adminId: Long, orderNo: String): AdminOrderPaymentView {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        if (order.effectivePaymentProvider == "alipay") return requireNotNull(alipayOrders).queryPayment(order, synchronize = true)
        val snapshot = snapshot(order)
        val observation = observePayment(snapshot)
        val updated = requireNotNull(transactions.execute {
            val order = lockCurrent(snapshot)
            applyPayment(order, observation)
            finishObservation(order)
            snapshot(order)
        })
        return paymentView(updated, observation)
    }

    override fun reconcilePayment(orderId: Long) {
        val candidate = transactions.execute { orderRepository.findById(orderId).orElse(null)?.let(::snapshot) } ?: return
        if (candidate.provider == "alipay") {
            requireNotNull(alipayOrders).reconcile(orderId)
            return
        }
        val paymentIntentId = when {
            candidate.paymentStatus == OrderPaymentStatus.REFUNDING -> {
                if (candidate.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)) reconcileConflictRefund(orderId)
                else reconcileRequestedRefund(orderId)
                return
            }
            candidate.paymentStatus == OrderPaymentStatus.REFUND_FAILED -> {
                if (candidate.paymentIntentId == null && candidate.sessionId == null) return
                // 只核对已存在的退款，补退仍由授权入口创建尝试。
                resolvePaymentIntent(candidate)
            }
            candidate.cancellationPending -> {
                reconcileCancellation(orderId)
                return
            }
            candidate.status == OrderStatus.PENDING_PAYMENT -> {
                val observation = observePayment(candidate)
                transactions.executeWithoutResult {
                    val order = lockCurrent(candidate)
                    applyPayment(order, observation)
                    finishObservation(order)
                }
                return
            }
            candidate.paymentStatus in COLLECTED_RECONCILIATION_STATUSES -> candidate.paymentIntentId ?: return
            else -> return
        }
        val refunds = stripeService.listPaymentRefunds(paymentIntentId)
        if (refunds.isEmpty()) return
        transactions.executeWithoutResult {
            val order = lockCurrent(candidate)
            bindPayment(order, paymentIntentId)
            synchronizeRefunds(order, refunds)
            finishObservation(order)
        }
    }

    override fun cancelAlipayUnpaid(orderId: Long, reason: String?, timeout: Boolean): Boolean =
        requireNotNull(alipayOrders).cancelUnpaid(orderId, reason, timeout)

    private fun processDispute(event: StripeWebhookEvent) {
        val reference = requireNotNull(event.paymentIntentId)
        val paymentIntentId = if (reference.startsWith("ch_")) {
            stripeDisputeService.resolvePaymentIntent(reference)
                ?: error("Stripe dispute charge has no PaymentIntent")
        } else reference
        val candidate = transactions.execute {
            orderRepository.findByPaymentIntentId(paymentIntentId)?.let(::snapshot)
        } ?: error("Stripe dispute payment has not been bound to an order")
        val dispute = stripeDisputeService.retrieve(requireNotNull(event.resourceId), paymentIntentId)
        check(candidate.provider == "stripe" && dispute.currency == candidate.currency && dispute.amount.signum() > 0) {
            "Stripe dispute does not match the order payment"
        }
        var lostAmount = dispute.amount
        if (dispute.providerStatus == "lost" && lostAmount < candidate.totalAmount) {
            val previousLosses = transactions.execute {
                outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                    "ORDER", candidate.id, PaymentDisputeCase.EVENT_TYPE,
                ).mapNotNull { PaymentDisputeCase.decodeOrNull(it.payload) }
                    .filter { it.disputeId != dispute.disputeId && it.currency == candidate.currency && it.providerStatus == "lost" }
                    .distinctBy { it.disputeId }
            }.orEmpty()
            if (lostAmount + previousLosses.sumOf { it.amount } >= candidate.totalAmount) {
                lostAmount += previousLosses.map { stripeDisputeService.retrieve(it.disputeId, paymentIntentId) }
                    .filter { it.providerStatus == "lost" && it.currency == candidate.currency }
                    .sumOf { it.amount }
            }
        }
        val fullLoss = dispute.providerStatus == "lost" && lostAmount >= candidate.totalAmount
        transactions.executeWithoutResult {
            val record = webhookEventRepository.lockByEventId(event.eventId) ?: error("Missing Stripe event")
            if (record.processedAt != null) return@executeWithoutResult
            val order = lockCurrent(candidate)
            val cases = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                "ORDER", candidate.id, PaymentDisputeCase.EVENT_TYPE,
            )
            val existing = cases.firstOrNull { PaymentDisputeCase.decodeOrNull(it.payload)?.disputeId == dispute.disputeId }
            val task = existing ?: OutboxEvent(
                aggregateType = "ORDER", aggregateId = candidate.id, eventType = PaymentDisputeCase.EVENT_TYPE,
            )
            val reversedLoss = dispute.providerStatus == "won" && order.hasFullDisputeLoss() &&
                (existing?.lastErrorCode == LATE_DISPUTE_WIN || PaymentDisputeCase.decodeOrNull(task.payload)?.providerStatus == "lost")
            val review = when {
                reversedLoss -> LATE_DISPUTE_WIN
                fullLoss || dispute.providerStatus in setOf("won", "warning_closed", "charge_refunded") -> null
                else -> "PAYMENT_DISPUTE_REVIEW_REQUIRED"
            }
            task.payload = dispute.encode()
            task.status = if (review == null) OutboxEvent.Status.ACKNOWLEDGED else OutboxEvent.Status.NEEDS_REPLAY
            task.acknowledgedAt = if (review == null) task.acknowledgedAt ?: clock.instant() else null
            task.lastErrorCode = review
            outboxEventRepository.save(task)
            val previouslyFullyRefunded = order.status == OrderStatus.REFUNDED ||
                order.deletedPreviousStatus == OrderStatus.REFUNDED || order.refundInventoryApplied
            if (fullLoss && !order.hasFullDisputeLoss() &&
                order.refundedAmount < order.totalAmount && order.paymentStatus != OrderPaymentStatus.REFUNDED
            ) {
                val alreadyClosed = order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
                val fulfilledBeforeDeletion = order.status == OrderStatus.DELETED && order.deletedPreviousStatus in setOf(
                    OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED,
                )
                val accountedSale = fulfilledBeforeDeletion || order.paidAt != null || order.status in COLLECTED_ORDER_STATUSES ||
                    order.refundPreviousStatus in COLLECTED_ORDER_STATUSES
                if (order.status != OrderStatus.DELETED && order.status != OrderStatus.REFUNDED) {
                    order.status = OrderStatus.CANCELLED
                }
                order.paymentStatus = OrderPaymentStatus.CANCELLED
                order.cancelledAt = order.cancelledAt ?: clock.instant()
                order.cancelReason = STRIPE_CHARGEBACK_LOST
                order.paymentCancellationPending = false
                orderRepository.saveAndFlush(order)
                // 已完成全退的订单只推进资金终态，沿用此前的履约状态和库存处理结果。
                if (!previouslyFullyRefunded && (!alreadyClosed || fulfilledBeforeDeletion)) {
                    paymentInventoryService.applyFullDisputeLoss(order, accountedSale)
                    if (!alreadyClosed) {
                        eventPublisher.publishInTx("ORDER", candidate.id, "CANCELLED", "{\"orderId\":${candidate.id}}")
                    }
                }
            }
            finishObservation(order)
            record.paymentIntentId = paymentIntentId
            record.processedAt = LocalDateTime.now(clock)
            webhookEventRepository.save(record)
        }
    }

    override fun queryAdminRefundStatus(adminId: Long, orderNo: String): OrderRefundStatusView {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        return if (order.effectivePaymentProvider == "alipay") requireNotNull(alipayOrders).queryRefund(order)
        else queryRefundStatus(snapshot(order))
    }

    override fun queryCustomerRefundStatus(customerId: Long, orderNo: String): OrderRefundStatusView {
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        if (order.customerFacingStatus == OrderStatus.DELETED ||
            (order.status == OrderStatus.DELETED && order.customerId != customerId)
        ) throw OrderNotFoundException()
        if (order.customerId != customerId) throw ForbiddenException("只能查询自己的订单退款")
        if (order.effectivePaymentProvider == "alipay") {
            val refund = requireNotNull(alipayOrders).queryRefund(order)
            if (refund.orderStatus != OrderStatus.DELETED) return refund
            val current = orderRepository.findById(requireNotNull(order.id)).orElseThrow { OrderNotFoundException() }
            return refund.copy(orderStatus = current.customerFacingStatus)
        }
        return try {
            queryRefundStatus(snapshot(order), customerOrder = order)
        } catch (ex: PaymentProviderException) {
            // 提供商退款记录已不存在（例如 mock 退款订单携带的伪 payment_intent），
            // 降级为本地订单数据返回，避免把 Stripe 的 404 resource_missing 透传给客户。
            if (ex.providerErrorCode != "resource_missing") throw ex
            logger.warn(
                "Stripe 退款记录缺失，降级为本地订单数据 orderNo={} providerErrorCode={}",
                order.orderNo, ex.providerErrorCode,
            )
            localRefundStatusFallback(order)
        }
    }

    /** 当 Stripe 已无对应退款记录时，用本地订单累计金额构造最小退款现状，只报告本地已知信息。 */
    private fun localRefundStatusFallback(order: OrderEntity): OrderRefundStatusView = OrderRefundStatusView(
        orderNo = order.orderNo,
        orderStatus = order.customerFacingStatus,
        paymentStatus = order.paymentStatus,
        stripeRefundId = null,
        providerRefundStatus = "PROVIDER_RECORD_UNAVAILABLE",
        refundAmount = null,
        amountMatchesOrder = null,
        refundedAmount = order.refundedAmount,
        remainingRefundableAmount = if (order.hasFullDisputeLoss()) BigDecimal.ZERO else
            (order.totalAmount - order.refundedAmount).coerceAtLeast(BigDecimal.ZERO),
        refunds = emptyList(),
        providerRefundId = null,
        paymentProvider = "stripe",
    )

    @Transactional
    override fun requestRefund(order: OrderEntity) {
        if (order.hasFullDisputeLoss()) return
        val orderId = requireNotNull(order.id)
        val cancelled = order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
        val eventType = if (cancelled) PAYMENT_CONFLICT_REFUND_EVENT else PAYMENT_REFUND_REQUESTED_EVENT
        val attemptKey = requireNotNull(order.currentRefundAttemptKey(cancelled)) { "Missing refund attempt key" }
        val payload = mapper.writeValueAsString(mapOf("orderId" to orderId, "refundAttemptKey" to attemptKey))
        eventPublisher.publishInTx("ORDER", orderId, eventType, payload)
    }

    @Transactional
    override fun cancelOrRefund(order: OrderEntity, reasonKey: String) {
        if (order.hasFullDisputeLoss()) return
        val orderId = requireNotNull(order.id)
        eventPublisher.publishInTx("ORDER", orderId, PAYMENT_CANCEL_OR_REFUND_EVENT, "{\"reasonKey\":\"$reasonKey\"}")
    }

    override fun reconcileRequestedRefund(orderId: Long, expectedAttemptKey: String?) =
        submitRefund(orderId, cancelled = false, expectedAttemptKey = expectedAttemptKey)

    override fun reconcileConflictRefund(orderId: Long, expectedAttemptKey: String?) =
        submitRefund(orderId, cancelled = true, expectedAttemptKey = expectedAttemptKey)

    override fun reconcileCancellation(orderId: Long) {
        val candidate = transactions.execute {
            val order = orderRepository.lockById(orderId) ?: return@execute null
            if (order.effectivePaymentProvider == "alipay") return@execute snapshot(order)
            if (!order.requiresCancellationCompensation() || order.paymentStatus in setOf(
                    OrderPaymentStatus.REFUNDED, OrderPaymentStatus.REFUND_FAILED,
                )) return@execute null
            if (order.paymentStatus != OrderPaymentStatus.REFUNDING) {
                order.refundAttemptKey = order.refundAttemptKey ?: refundIdempotencyKey(order.orderNo)
                order.refundPreviousStatus = order.status
                order.refundPreviousPaymentStatus = order.paymentStatus
                order.paymentCancellationPending = true
            }
            snapshot(order)
        } ?: return
        if (candidate.provider == "alipay") {
            requireNotNull(alipayOrders).reconcile(orderId)
            return
        }
        if (candidate.paymentStatus == OrderPaymentStatus.REFUNDING) {
            submitRefund(orderId, cancelled = true)
            return
        }
        val observation = observePayment(candidate, allowNoReference = true)
        val afterQuery = requireNotNull(transactions.execute {
            val order = lockCurrent(candidate)
            bindPayment(order, observation.paymentIntentId)
            val captured = observation.payment?.amountReceived
            if (order.paidAt == null && observation.payment?.status == PaymentStatus.SUCCEEDED &&
                captured != null && captured.currency == order.currency &&
                captured.value.compareTo(order.totalAmount) == 0
            ) {
                PaymentSettlementEvidence.recordReceipt(
                    outboxEventRepository, order, requireNotNull(observation.paymentIntentId), observation.capturedAt, clock.instant(),
                )
            }
            if (observation.refunds.isNotEmpty()) synchronizeRefunds(order, observation.refunds)
            finishObservation(order)
            snapshot(order)
        })
        if (afterQuery.paymentStatus in setOf(OrderPaymentStatus.REFUNDED, OrderPaymentStatus.REFUND_FAILED)) return
        if (afterQuery.paymentStatus == OrderPaymentStatus.REFUNDING) {
            submitRefund(orderId, cancelled = true)
            return
        }
        val refund = paymentIntentCoordinator.cancelOrRefund(
            afterQuery.sessionId, afterQuery.paymentIntentId, requireNotNull(afterQuery.attemptKey),
        )
        transactions.executeWithoutResult {
            val order = lockCurrent(afterQuery)
            if (refund == null) {
                order.paymentCancellationPending = false
            } else {
                bindPayment(order, requireNotNull(refund.paymentIntent ?: afterQuery.paymentIntentId))
                order.stripeRefundId = requireNotNull(refund.id?.takeIf { it.isNotBlank() })
                order.paymentStatus = OrderPaymentStatus.REFUNDING
                // 先保存创建结果。首次对账核验退款并入队通知后，再记录已核实的退款申请时间。
                order.refundRequestedAt = null
            }
            finishObservation(order)
        }
        if (refund != null) submitRefund(orderId, cancelled = true, expectedAttemptKey = afterQuery.attemptKey)
    }

    private fun submitRefund(orderId: Long, cancelled: Boolean, expectedAttemptKey: String? = null) {
        val candidate = transactions.execute {
            val order = orderRepository.lockById(orderId) ?: return@execute null
            if (order.effectivePaymentProvider == "alipay") return@execute snapshot(order)
            if (order.hasFullDisputeLoss()) return@execute null
            val allowed = if (cancelled) order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
                 else order.status in setOf(OrderStatus.REFUNDING, OrderStatus.REFUNDED)
            if (!allowed || order.paymentStatus != OrderPaymentStatus.REFUNDING) return@execute null
            val attemptKey = order.currentRefundAttemptKey(cancelled)
            if (expectedAttemptKey != null && attemptKey != expectedAttemptKey) return@execute null
            order.refundAttemptKey = requireNotNull(attemptKey) { "Missing refund attempt key" }
            snapshot(order)
        } ?: return
        if (candidate.provider == "alipay") {
            requireNotNull(alipayOrders).reconcileRefund(orderId, expectedAttemptKey)
            return
        }
        val paymentIntentId = resolvePaymentIntent(candidate)
        val existing = stripeService.listPaymentRefunds(paymentIntentId)
        val afterQuery = requireNotNull(transactions.execute {
            val order = lockCurrent(candidate)
            bindPayment(order, paymentIntentId)
            synchronizeRefunds(order, existing)
            finishObservation(order)
            snapshot(order)
        })
        if (afterQuery.paymentStatus != OrderPaymentStatus.REFUNDING || afterQuery.refundId != null) return
        if (existing.any { it.refund.status in PENDING_REFUND_STATUSES }) throw PaymentOperationBusyException(paymentIntentId)
        val attemptKey = requireNotNull(afterQuery.attemptKey)
        val response = paymentIntentCoordinator.refund(paymentIntentId, attemptKey)
        val refund = response.toPaymentRefund()
        check(refund.providerPaymentId == paymentIntentId && refund.amount.currency == afterQuery.currency &&
            refund.amount.value <= afterQuery.totalAmount &&
            response.metadata?.get("refundAttemptKey") in setOf(null, attemptKey)
        ) { "Stripe refund does not match the requested payment or attempt" }
        val createdSnapshot = transactions.execute {
            val order = orderRepository.lockById(orderId) ?: return@execute null
            // Reconciliation may have advanced the revision while the request was in flight.
            // Accept this identity only for the same still-active attempt and payment.
            val closed = order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
            if (order.effectivePaymentProvider != "stripe" || closed != cancelled || order.hasFullDisputeLoss() ||
                order.paymentStatus != OrderPaymentStatus.REFUNDING || order.refundAttemptKey != attemptKey ||
                order.paymentIntentId != paymentIntentId || order.currency != refund.amount.currency ||
                refund.amount.value > order.totalAmount
            ) return@execute null
            check(order.stripeRefundId == null || order.stripeRefundId == refund.providerRefundId) {
                "Stripe returned a different refund for this attempt"
            }
            if (order.stripeRefundId == null) {
                order.stripeRefundId = refund.providerRefundId
                if (refund.status in PENDING_REFUND_STATUSES || refund.status == PaymentRefundStatus.SUCCEEDED) {
                    order.refundRequestedAt = order.refundRequestedAt ?: LocalDateTime.now(clock)
                    publishRefundNotice(
                        order, StripeRefundDetails(refund, attemptKey), REFUND_REQUESTED_NOTICE_EVENT, matchesLocalAttempt = true,
                    )
                }
                finishObservation(order)
            }
            snapshot(order)
        } ?: return
        val latest = stripeService.listPaymentRefunds(paymentIntentId)
        val created = latest.firstOrNull { it.refund.providerRefundId == refund.providerRefundId }
            ?: throw IllegalStateException("Created refund is not yet queryable")
        transactions.executeWithoutResult {
            val order = lockCurrent(createdSnapshot)
            check(created.attemptKey == order.refundAttemptKey) { "Refund belongs to another attempt" }
            synchronizeRefunds(order, latest)
            finishObservation(order)
        }
    }

    private fun queryRefundStatus(candidate: PaymentSnapshot, customerOrder: OrderEntity? = null): OrderRefundStatusView {
        if (candidate.paymentStatus !in setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED,
                OrderPaymentStatus.PARTIALLY_REFUNDED, OrderPaymentStatus.REFUNDED) && candidate.refundId == null &&
            customerOrder?.hasRefundHistory() != true
        ) throw OrderStatusException("当前订单没有可查询的退款")
        val paymentIntentId = resolvePaymentIntent(candidate)
        val refunds = stripeService.listPaymentRefunds(paymentIntentId)
        return requireNotNull(transactions.execute {
            val order = lockCurrent(candidate)
            if (customerOrder == null || order.status != OrderStatus.DELETED) {
                bindPayment(order, paymentIntentId)
                synchronizeRefunds(order, refunds)
                finishObservation(order)
            }
            val refund = refunds.singleOrNull()?.refund
            val pendingAmount = refunds.sumOf {
                if (it.refund.status in PENDING_REFUND_STATUSES) it.refund.amount.value else BigDecimal.ZERO
            }
            OrderRefundStatusView(
                orderNo = order.orderNo,
                orderStatus = if (customerOrder == null) order.status else order.customerFacingStatus,
                paymentStatus = order.paymentStatus,
                stripeRefundId = refund?.providerRefundId,
                providerRefundStatus = refund?.status?.name,
                refundAmount = refund?.amount,
                amountMatchesOrder = refund?.let { it.amount.value.compareTo(order.totalAmount) == 0 },
                refundedAmount = order.refundedAmount,
                remainingRefundableAmount = if (order.hasFullDisputeLoss()) BigDecimal.ZERO else
                    (order.totalAmount - order.refundedAmount - pendingAmount).coerceAtLeast(BigDecimal.ZERO),
                refunds = refunds.map {
                    OrderRefundDetailView(it.refund.providerRefundId, it.refund.status.name, it.refund.amount)
                },
            )
        })
    }

    private fun observePayment(
        candidate: PaymentSnapshot,
        allowNoReference: Boolean = false,
        completedEventId: String? = null,
        paidEventId: String? = null,
        enforceCheckoutDeadline: Boolean = true,
    ): PaymentObservation {
        val session = candidate.sessionId?.let(stripeService::retrieveCheckoutSession)
        check(session == null || session.id == candidate.sessionId) { "Checkout Session mismatch" }
        check(candidate.paymentIntentId == null || session?.paymentIntentId == null ||
            candidate.paymentIntentId == session.paymentIntentId) { "Checkout PaymentIntent mismatch" }
        val paymentIntentId = candidate.paymentIntentId ?: session?.paymentIntentId
        val payment = paymentIntentId?.let { stripeService.queryPayment(PaymentQueryRequest(it)) }
        check(payment == null || payment.providerPaymentId == paymentIntentId) { "PaymentIntent mismatch" }
        if (session == null && payment == null && !allowNoReference) throw OrderStatusException("订单尚未创建 Stripe 支付记录")
        val refunds = if (paymentIntentId != null && (payment?.status == PaymentStatus.SUCCEEDED ||
                candidate.paymentStatus in setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.PARTIALLY_REFUNDED,
                    OrderPaymentStatus.REFUNDED, OrderPaymentStatus.REFUND_FAILED))) {
            stripeService.listPaymentRefunds(paymentIntentId)
        } else emptyList()
        val expiry = candidate.expiresAt
        val checkoutCompletedLate = enforceCheckoutDeadline && candidate.status == OrderStatus.PENDING_PAYMENT && expiry != null &&
            (payment?.status == PaymentStatus.SUCCEEDED || session?.paymentStatus == "paid") &&
            session != null && !clock.instant().isBefore(expiry) &&
            checkoutCompletedAt(candidate.id, session, completedEventId).epochSecond > expiry.epochSecond
        val mayNeedReceiptDate = enforceCheckoutDeadline && candidate.paidAt == null && session != null &&
            payment?.status == PaymentStatus.SUCCEEDED && (
                checkoutCompletedLate || candidate.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED) ||
                    (candidate.status == OrderStatus.PENDING_PAYMENT && refunds.isNotEmpty()) ||
                    PaymentSettlementEvidence.hasUndatedReceipt(outboxEventRepository, candidate.id)
                )
        val capturedAt = if (mayNeedReceiptDate && session != null) {
            recordedCheckoutTime(candidate.id, session.id, "checkoutPaidAt") ?: try {
                stripeService.checkoutCompletedAt(session, paidEventId, paidOnly = true)
            } catch (_: PaymentProviderException) {
                null
            }
        } else null
        return PaymentObservation(session, payment, paymentIntentId, refunds, checkoutCompletedLate, capturedAt)
    }

    private fun checkoutCompletedAt(orderId: Long, session: StripeCheckoutSession, completedEventId: String?): Instant =
        recordedCheckoutTime(orderId, session.id, "checkoutCompletedAt") ?: stripeService.checkoutCompletedAt(session, completedEventId)
            ?: throw CheckoutCompletionTimeUnavailableException()

    private fun recordedCheckoutTime(orderId: Long, sessionId: String, field: String): Instant? =
        outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType("PAYMENT", orderId, "STRIPE_WEBHOOK")
            .asSequence()
            .map { mapper.readTree(it.payload) }
            .filter { it.path("checkoutSessionId").asString(null) == sessionId }
            .mapNotNull { it.get(field)?.takeIf { value -> value.isIntegralNumber }?.asLong() }
            .minOrNull()?.let(Instant::ofEpochSecond)

    private fun applyPayment(order: OrderEntity, observation: PaymentObservation, eventType: String? = null) {
        val session = observation.session
        val payment = observation.payment
        val collectionReported = payment?.status == PaymentStatus.SUCCEEDED || session?.paymentStatus == "paid"
        if (collectionReported) requireCapturedAmount(payment, order.totalAmount, order.currency)
        val amount = payment?.amount ?: session?.amount
        if (amount == null || amount.currency != order.currency || amount.value.compareTo(order.totalAmount) != 0) {
            throw OrderStatusException("Stripe 收款金额或币种与订单不一致，未更新订单")
        }
        session?.amount?.let {
            if (it.currency != order.currency || it.value.compareTo(order.totalAmount) != 0) {
                throw OrderStatusException("Stripe Checkout 金额或币种与订单不一致，未更新订单")
            }
        }
        bindPayment(order, observation.paymentIntentId)
        when {
            collectionReported -> {
                if (observation.checkoutCompletedLate) cancelExpiredPendingOrder(order, LATE_CHECKOUT_REASON)
                markPaid(order, observation.paymentIntentId, observation.capturedAt)
                if (observation.refunds.isNotEmpty()) synchronizeRefunds(order, observation.refunds)
            }
            payment?.status == PaymentStatus.PROCESSING || payment?.rawStatus == "requires_action" -> {
                if (order.status == OrderStatus.PENDING_PAYMENT && order.paymentStatus == OrderPaymentStatus.PENDING_PAYMENT) {
                    order.paymentStatus = OrderPaymentStatus.PROCESSING
                }
            }
            (session?.status == "expired" && session.paymentStatus == "unpaid" &&
                (payment == null || payment.status == PaymentStatus.CANCELLED ||
                    payment.rawStatus in setOf("requires_payment_method", "requires_confirmation"))) ||
                payment?.status == PaymentStatus.CANCELLED ||
                (session?.status == "complete" && payment?.rawStatus == "requires_payment_method" &&
                    (payment.failureCode != null || eventType == "checkout.session.async_payment_failed")) -> {
                if (order.status == OrderStatus.PENDING_PAYMENT && order.paymentStatus in setOf(
                        OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING,
                    )) {
                    order.paymentStatus = OrderPaymentStatus.PENDING_PAYMENT
                    cancelExpiredPendingOrder(order, "PROVIDER_PAYMENT_FAILED_OR_EXPIRED")
                } else if (order.requiresCancellationCompensation() && order.paymentStatus == OrderPaymentStatus.CANCELLED) {
                    order.paymentCancellationPending = false
                }
            }
            session?.status == "complete" -> {
                if (order.status == OrderStatus.PENDING_PAYMENT && order.paymentStatus == OrderPaymentStatus.PENDING_PAYMENT) {
                    order.paymentStatus = OrderPaymentStatus.PROCESSING
                }
            }
        }
    }

    private fun requireCapturedAmount(payment: PaymentTransaction?, total: BigDecimal, currency: String) {
        val received = payment?.amountReceived
        if (payment?.status != PaymentStatus.SUCCEEDED || received == null ||
            received.currency != currency || received.value.compareTo(total) != 0
        ) {
            throw OrderStatusException("Stripe 实收金额或币种与订单不一致，未更新订单")
        }
    }

    private fun paymentView(candidate: PaymentSnapshot, observation: PaymentObservation): AdminOrderPaymentView {
        val payment = observation.payment
        val session = observation.session
        val collectionReported = payment?.status == PaymentStatus.SUCCEEDED || session?.paymentStatus == "paid"
        val amount = if (collectionReported) {
            payment?.amountReceived?.takeIf { payment.status == PaymentStatus.SUCCEEDED }
        } else payment?.amount ?: session?.amount
        return AdminOrderPaymentView(
            orderNo = candidate.orderNo, orderStatus = candidate.status, paymentStatus = candidate.paymentStatus,
            provider = stripeService.provider, providerStatus = payment?.status ?: session?.collectionStatus ?: PaymentStatus.UNKNOWN,
            querySource = if (payment != null) AdminOrderPaymentQuerySource.PAYMENT_INTENT else AdminOrderPaymentQuerySource.CHECKOUT_SESSION,
            paymentIntentId = observation.paymentIntentId, checkoutSessionId = candidate.sessionId,
            paymentIntentStatus = payment?.rawStatus, checkoutSessionStatus = session?.status,
            checkoutPaymentStatus = session?.paymentStatus, amount = amount,
            amountMatchesOrder = amount?.let { it.currency == candidate.currency && it.value.compareTo(candidate.totalAmount) == 0 }
                ?: false.takeIf { collectionReported },
            failureCode = payment?.failureCode, failureMessage = payment?.failureMessage,
        )
    }

    private fun resolvePaymentIntent(candidate: PaymentSnapshot): String = candidate.paymentIntentId
        ?: candidate.sessionId?.let(stripeService::retrieveCheckoutSession)?.paymentIntentId
        ?: throw OrderStatusException("订单缺少可查询的 Stripe 支付记录")

    private fun bindPayment(order: OrderEntity, paymentIntentId: String?) {
        if (paymentIntentId == null) return
        check(order.paymentIntentId == null || order.paymentIntentId == paymentIntentId) { "PaymentIntent mismatch" }
        order.paymentIntentId = paymentIntentId
    }

    private fun lockCurrent(expected: PaymentSnapshot): OrderEntity {
        val order = orderRepository.lockById(expected.id) ?: throw OrderNotFoundException()
        if (snapshot(order) != expected) throw PaymentObservationChangedException()
        return order
    }

    private fun finishObservation(order: OrderEntity) {
        order.paymentRevision += 1
        order.paymentReconciledAt = LocalDateTime.now(clock)
        order.paymentReconcileError = null
        orderRepository.saveAndFlush(order)
    }

    private fun snapshot(order: OrderEntity) = PaymentSnapshot(
        requireNotNull(order.id), order.orderNo, order.customerId, order.status, order.paymentStatus,
        order.paymentIntentId, order.stripeCheckoutSessionId, order.refundAttemptKey, order.stripeRefundId,
        order.paymentRevision, order.totalAmount, order.currency, order.paymentCancellationPending, order.effectivePaymentProvider,
        order.expiresAt, order.paidAt,
    )

    private fun publishRefundNotice(
        order: OrderEntity,
        details: StripeRefundDetails,
        eventType: String,
        matchesLocalAttempt: Boolean,
        holdForHistoricalDeliveryCheck: Boolean = false,
    ) {
        val orderId = requireNotNull(order.id)
        val notice = PaymentRefundNotice(
            orderId = orderId,
            refundAttemptKey = details.attemptKey ?: order.refundAttemptKey.takeIf { matchesLocalAttempt },
            refund = details.refund,
            requestedAt = order.refundRequestedAt.takeIf { matchesLocalAttempt },
            confirmedAt = LocalDateTime.now(clock).takeIf { eventType == REFUND_CONFIRMED_EVENT },
            reason = order.refundReason.takeIf { matchesLocalAttempt },
            reasonDetail = order.refundReasonDetail.takeIf { matchesLocalAttempt },
            paymentProvider = "stripe",
        )
        val payload = PaymentRefundNoticeCodec.encode(notice)
        if (holdForHistoricalDeliveryCheck) {
            outboxEventRepository.save(
                OutboxEvent(
                    aggregateType = "ORDER", aggregateId = orderId, eventType = eventType, payload = payload,
                    status = OutboxEvent.Status.NEEDS_REPLAY,
                    lastErrorCode = PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE,
                ),
            )
        } else {
            eventPublisher.publishInTx("ORDER", orderId, eventType, payload)
        }
    }

    /** 调用方持有订单行锁；所有入口使用同一份远端退款现状与累计金额。 */
    private fun synchronizeRefunds(order: OrderEntity, refunds: List<StripeRefundDetails>) {
        if (refunds.isEmpty()) return
        check(refunds.all {
            it.refund.providerPaymentId == order.paymentIntentId && it.refund.amount.currency == order.currency
        }) { "Stripe refunds do not match the order payment or currency" }
        val successful = refunds.filter { it.refund.status == PaymentRefundStatus.SUCCEEDED }
        val refunded = successful.sumOf { it.refund.amount.value }
        check(refunded <= order.totalAmount) { "Stripe refund total exceeds the order amount" }
        val closed = order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
        // 一个旧事件不能绑定到新申请；旧申请的失败也不能清掉新申请。
        val activeLocalAttempt = order.paymentStatus == OrderPaymentStatus.REFUNDING &&
            (order.refundAttemptKey != null || order.stripeRefundId == null)
        val attemptKey = if (activeLocalAttempt) order.currentRefundAttemptKey(closed) else order.refundAttemptKey
        val bound = refunds.firstOrNull {
            it.refund.providerRefundId == order.stripeRefundId
        }
        val awaitingCancellationRefund = closed && order.paymentCancellationPending && activeLocalAttempt &&
            order.stripeRefundId != null && order.refundRequestedAt == null
        if (activeLocalAttempt && order.stripeRefundId != null && bound == null) return
        if (awaitingCancellationRefund || (activeLocalAttempt && bound?.attemptKey != null)) {
            check(bound?.attemptKey == attemptKey) { "Refund belongs to another attempt" }
        }
        val current = bound ?: refunds.firstOrNull {
            attemptKey != null && it.attemptKey == attemptKey
        }
        val matchingAttempt = current?.attemptKey != null && current.attemptKey == attemptKey
        val newlyVerified = activeLocalAttempt && matchingAttempt && (order.stripeRefundId == null || awaitingCancellationRefund)
        // Some historical cancellation refunds predate attempt metadata. Accept their bound channel
        // identity for manual review only. A Dashboard refund also sets refundRequestedAt locally.
        val historicalBinding = bound != null && order.refundRequestedAt != null &&
            (matchingAttempt || (bound.attemptKey == null && closed && order.paymentCancellationPending))
        val pending = refunds.firstOrNull { it.refund.status in PENDING_REFUND_STATUSES }
        val previousStatus = if (order.status == OrderStatus.REFUNDING) {
            order.refundPreviousStatus ?: when {
                order.deliveredAt != null -> OrderStatus.DELIVERED
                order.shippedAt != null -> OrderStatus.SHIPPED
                else -> OrderStatus.PAID
            }
        } else if (order.status == OrderStatus.PENDING_PAYMENT) OrderStatus.PAID else order.status
        val previouslyFullyRefunded = order.refundInventoryApplied || previousStatus == OrderStatus.REFUNDED ||
            order.deletedPreviousStatus == OrderStatus.REFUNDED || order.paymentStatus == OrderPaymentStatus.REFUNDED
        val previousRefundedAmount = order.refundedAmount
        order.refundedAmount = refunded

        if (current != null && (newlyVerified || historicalBinding) &&
            !order.hasFullDisputeLoss() &&
            (current.refund.status in PENDING_REFUND_STATUSES || current.refund.status == PaymentRefundStatus.SUCCEEDED)
        ) {
            val refundId = current.refund.providerRefundId
            val requestEvents = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                "ORDER", requireNotNull(order.id), REFUND_REQUESTED_NOTICE_EVENT,
            )
            val sameRefund = requestEvents.any { it.payload.refundNoticeId() == refundId }
            if (activeLocalAttempt) {
                order.stripeRefundId = refundId
                order.refundRequestedAt = order.refundRequestedAt ?: LocalDateTime.now(clock)
            }
            if (!sameRefund) {
                // Older acknowledged request notices could have been removed by retention.
                val historicalDeliveryUnknown = historicalBinding ||
                    requestEvents.any { it.payload.refundNoticeId() == null }
                publishRefundNotice(order, current, REFUND_REQUESTED_NOTICE_EVENT, matchingAttempt, historicalDeliveryUnknown)
            }
        }

        val orderId = requireNotNull(order.id)
        val confirmations = outboxEventRepository.findRefundConfirmationPayloads(orderId)
        if (successful.isNotEmpty()) {
            val confirmedIds = confirmations.map { it.refundNoticeId() }.toSet()
            successful.filter { it.refund.providerRefundId !in confirmedIds }.forEach { details ->
                val matchesLocalAttempt = current == details &&
                    (attemptKey == null || details.attemptKey == null || details.attemptKey == attemptKey)
                publishRefundNotice(order, details, REFUND_CONFIRMED_EVENT, matchesLocalAttempt, null in confirmedIds)
            }
        }
        val terminalFailures = refunds.filter { it.refund.status in setOf(PaymentRefundStatus.FAILED, PaymentRefundStatus.CANCELLED) }
        if (confirmations.isNotEmpty() && terminalFailures.isNotEmpty()) {
            val posted = confirmations.mapNotNull {
                runCatching { PaymentRefundNoticeCodec.decodeForDelivery(it, orderId, REFUND_CONFIRMED_EVENT).refund }.getOrNull()
            }.groupBy { it.providerRefundId }
            val recorded = outboxEventRepository.findAllByAggregateTypeAndAggregateIdAndEventType(
                "ORDER", orderId, PaymentSettlementEvidence.REFUND_REVERSAL,
            ).mapNotNull(PaymentSettlementEvidence::decode).map { it.refundRef }.toMutableSet()
            val previousKnownRefunds = posted.filterKeys { it !in recorded }.values.sumOf { it.first().amount.value }
            for (details in terminalFailures) {
                val refund = details.refund
                // 已在旧版本调低的余额无法证明冲正归期，不能在本次重查时重复增加资金。
                if (previousKnownRefunds.compareTo(previousRefundedAmount) != 0) break
                val original = posted[refund.providerRefundId] ?: continue
                if (original.any { it.providerPaymentId != refund.providerPaymentId ||
                        it.amount.currency != refund.amount.currency || it.amount.value.compareTo(refund.amount.value) != 0
                    } || !recorded.add(refund.providerRefundId)
                ) continue
                outboxEventRepository.save(PaymentSettlementEvidence.event(
                    orderId, PaymentSettlementEvidence.REFUND_REVERSAL,
                    PaymentSettlementEvidence.Entry(refund.providerPaymentId, refund.providerRefundId, refund.amount), clock.instant(),
                ))
            }
        }

        if (order.hasFullDisputeLoss()) return

        if (successful.isNotEmpty() && refunded.compareTo(order.totalAmount) == 0) {
            val fulfilledBeforeDeletion = order.status == OrderStatus.DELETED && order.deletedPreviousStatus in setOf(
                OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED,
            )
            val applyRefundInventory = !previouslyFullyRefunded && (!closed || fulfilledBeforeDeletion)
            val wasCollected = fulfilledBeforeDeletion || order.paidAt != null || (order.status != OrderStatus.PENDING_PAYMENT && previousStatus in setOf(
                OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED,
            ))
            order.stripeRefundId = current?.takeIf { it.refund.status == PaymentRefundStatus.SUCCEEDED }
                ?.refund?.providerRefundId ?: successful.first().refund.providerRefundId
            order.paymentStatus = OrderPaymentStatus.REFUNDED
            if (previousStatus in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
                order.refundPreviousStatus = previousStatus
            }
            if (!closed) order.status = OrderStatus.REFUNDED
            order.paymentCancellationPending = false
            order.refundedAt = order.refundedAt ?: LocalDateTime.now(clock)
            // 同一订单锁和事务内保存幂等标记；后续 SKU 批量更新可能 clear 持久化上下文。
            if (applyRefundInventory) order.refundInventoryApplied = true
            orderRepository.saveAndFlush(order)
            if (applyRefundInventory) {
                paymentInventoryService.applyFullRefund(order, wasCollected)
                eventPublisher.publishInTx("ORDER", orderId, "REFUNDED", "{\"orderId\":$orderId}")
            }
            return
        }

        if (activeLocalAttempt && current == null) {
            // 外部部分退款计入累计金额，但不能取代尚待提交的新申请。
            orderRepository.save(order)
            return
        }
        // 退款事件先到时，已核对的实收补记销量。
        if (order.status == OrderStatus.PENDING_PAYMENT &&
            (refunded.signum() > 0 || pending != null)
        ) {
            order.status = OrderStatus.PAID
            order.paymentStatus = OrderPaymentStatus.PAID
            order.paidAt = clock.instant()
            orderRepository.saveAndFlush(order)
            orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
                paymentInventoryService.account(order, it, PaymentInventoryOperation.INCREMENT_SALES)
            }
            // SKU 更新会清空持久化上下文，各退款分支会显式保存最终订单。
            eventPublisher.publishInTx("ORDER", orderId, "PAID", "{\"orderId\":$orderId}")
        }
        val tracked = current?.takeIf { it.refund.status in PENDING_REFUND_STATUSES } ?: pending
        if (tracked != null) {
            if (order.paymentStatus != OrderPaymentStatus.REFUNDING || tracked != current) {
                order.refundPreviousStatus = previousStatus
                if (order.paymentStatus != OrderPaymentStatus.REFUNDING) {
                    order.refundPreviousPaymentStatus = order.paymentStatus
                    order.refundRequestedAt = LocalDateTime.now(clock)
                }
                order.refundAttemptKey = tracked.attemptKey
            }
            if (!closed && !previouslyFullyRefunded) order.status = OrderStatus.REFUNDING
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            order.stripeRefundId = tracked.refund.providerRefundId
            if (closed) order.paymentCancellationPending = true
            orderRepository.save(order)
            return
        }
        if (previouslyFullyRefunded || (closed && (
                order.paymentStatus == OrderPaymentStatus.REFUND_FAILED || refunded < previousRefundedAmount
            ))
        ) {
            // 全退后的冲正保留履约终态，补退成功时不再回库或冲减销量。
            if (!closed) order.status = OrderStatus.REFUNDED
            order.paymentStatus = OrderPaymentStatus.REFUND_FAILED
            if (closed) order.paymentCancellationPending = true
            orderRepository.save(order)
            return
        }
        if (current?.refund?.status in setOf(PaymentRefundStatus.FAILED, PaymentRefundStatus.CANCELLED)) {
            order.stripeRefundId = current?.refund?.providerRefundId
            order.status = previousStatus
            order.paymentStatus = when {
                closed -> OrderPaymentStatus.REFUND_FAILED
                refunded.signum() > 0 -> OrderPaymentStatus.PARTIALLY_REFUNDED
                else -> OrderPaymentStatus.PAID
            }
            if (closed) order.paymentCancellationPending = true
            orderRepository.save(order)
            return
        }
        if (refunded.signum() > 0) {
            order.status = previousStatus
            order.paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
            order.stripeRefundId = successful.first().refund.providerRefundId
            if (refunded > previousRefundedAmount) order.refundedAt = LocalDateTime.now(clock)
            if (closed) order.paymentCancellationPending = true
        }
        orderRepository.save(order)
    }

    private fun markPaid(order: OrderEntity, paymentIntentId: String?, capturedAt: Instant?) {
        if (order.hasFullDisputeLoss()) return
        if (capturedAt != null && paymentIntentId != null &&
            PaymentSettlementEvidence.hasUndatedReceipt(outboxEventRepository, requireNotNull(order.id))
        ) {
            PaymentSettlementEvidence.recordReceipt(outboxEventRepository, order, paymentIntentId, capturedAt, clock.instant())
        }
        if (recordOrderCollection(order, clock.instant(), orderRepository, orderItemRepository, paymentInventoryService, eventPublisher)) return
        if (order.requiresCancellationCompensation() &&
            order.paymentStatus !in setOf(OrderPaymentStatus.REFUNDED, OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED)
        ) {
            val paymentRef = requireNotNull(paymentIntentId) { "Paid Checkout session did not include a PaymentIntent" }
            if (order.paidAt == null) {
                PaymentSettlementEvidence.recordReceipt(outboxEventRepository, order, paymentRef, capturedAt, clock.instant())
            }
            order.refundPreviousStatus = order.status
            order.refundPreviousPaymentStatus = order.paymentStatus
            order.refundAttemptKey = order.refundAttemptKey ?: refundIdempotencyKey(order.orderNo)
            order.refundRequestedAt = LocalDateTime.now(clock)
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            order.paymentCancellationPending = true
            requestRefund(order)
        }
    }

    private fun OrderEntity.currentRefundAttemptKey(cancelled: Boolean): String? =
        refundAttemptKey ?: if (cancelled) refundIdempotencyKey(orderNo)
        else refundRequestedAt?.let { "$orderNo:requested-refund:$it" }

    private fun String.refundNoticeId(): String? = runCatching {
        mapper.readTree(this).path("refund").path("providerRefundId").asString(null)?.takeIf(String::isNotBlank)
    }.getOrNull()

    private fun cancelExpiredPendingOrder(order: OrderEntity, reason: String = "CHECKOUT_SESSION_EXPIRED") {
        if (order.status != OrderStatus.PENDING_PAYMENT ||
            order.paymentStatus !in setOf(OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING)
        ) return
        val orderId = requireNotNull(order.id)
        order.status = OrderStatus.CANCELLED
        order.paymentStatus = OrderPaymentStatus.CANCELLED
        order.cancelledAt = clock.instant()
        order.cancelReason = reason
        order.paymentCancellationPending = false
        orderRepository.saveAndFlush(order)
        orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
            paymentInventoryService.account(order, it, PaymentInventoryOperation.RESTOCK)
        }
        eventPublisher.publishInTx("ORDER", orderId, "TIMEOUT", "{\"orderId\":$orderId}")
        eventPublisher.publishInTx("ORDER", orderId, "CANCELLED", "{\"orderId\":$orderId}")
    }

    private fun OrderEntity.requiresCancellationCompensation(): Boolean =
        !hasFullDisputeLoss() && (status == OrderStatus.CANCELLED || (status == OrderStatus.DELETED &&
            deletedPreviousStatus !in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED) &&
            (paymentCancellationPending || paymentStatus in setOf(
                OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING,
                OrderPaymentStatus.CANCELLED, OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED,
            ))))

    private fun OrderEntity.hasFullDisputeLoss(): Boolean = cancelReason == STRIPE_CHARGEBACK_LOST

    private data class PaymentSnapshot(
        val id: Long, val orderNo: String, val customerId: Long, val status: OrderStatus,
        val paymentStatus: OrderPaymentStatus, val paymentIntentId: String?, val sessionId: String?,
        val attemptKey: String?, val refundId: String?, val revision: Long,
        val totalAmount: BigDecimal, val currency: String, val cancellationPending: Boolean, val provider: String,
        val expiresAt: Instant?, val paidAt: Instant?,
    )
    private data class PaymentObservation(
        val session: StripeCheckoutSession?, val payment: PaymentTransaction?, val paymentIntentId: String?,
        val refunds: List<StripeRefundDetails>, val checkoutCompletedLate: Boolean, val capturedAt: Instant?,
    )
    private companion object {
        const val PAYMENT_CANCEL_OR_REFUND_EVENT = "PAYMENT_CANCEL_OR_REFUND"
        const val PAYMENT_CONFLICT_REFUND_EVENT = "PAYMENT_CONFLICT_REFUND"
        const val PAYMENT_REFUND_REQUESTED_EVENT = "PAYMENT_REFUND_REQUESTED"
        const val REFUND_REQUESTED_NOTICE_EVENT = "REFUND_REQUESTED_NOTICE"
        const val REFUND_CONFIRMED_EVENT = "REFUND_CONFIRMED"
        const val LATE_DISPUTE_WIN = "STRIPE_CHARGEBACK_LATE_WIN_REVIEW_REQUIRED"
        const val LATE_CHECKOUT_REASON = "STRIPE_CHECKOUT_COMPLETED_AFTER_DEADLINE"
        val COLLECTED_ORDER_STATUSES = setOf(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
        val PAID_CHECKOUT_EVENTS = setOf("checkout.session.completed", "checkout.session.async_payment_succeeded")
        val SUPPORTED_EVENTS = setOf("checkout.session.completed", "checkout.session.async_payment_succeeded",
            "checkout.session.async_payment_failed", "checkout.session.expired", "refund.created", "refund.failed", "refund.updated") +
            PaymentDisputeCase.webhookEventTypes
        val COLLECTED_RECONCILIATION_STATUSES = setOf(
            OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED, OrderPaymentStatus.REFUNDED,
        )
        val PENDING_REFUND_STATUSES = setOf(PaymentRefundStatus.PENDING, PaymentRefundStatus.PROCESSING, PaymentRefundStatus.UNKNOWN)
        val mapper = JsonMapper()
        val logger = LoggerFactory.getLogger(OrderPaymentServiceImpl::class.java)
        fun refundIdempotencyKey(orderNo: String): String = "$orderNo:cancelled-order-refund"
    }
}

/** 查询期间本地状态已推进，丢弃旧快照，由任务重试或下一轮对账重新查询。 */
class PaymentObservationChangedException : RuntimeException("Payment changed while querying Stripe; retry reconciliation")

internal class CheckoutCompletionTimeUnavailableException :
    RuntimeException("Stripe Checkout completion time is not yet available")
