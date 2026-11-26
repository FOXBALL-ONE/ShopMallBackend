package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.OrderCheckoutService
import top.foxball.shopmall.service.OrderCheckoutView
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentCancelRequest
import top.foxball.shopmall.service.payMent.PaymentCreateRequest
import top.foxball.shopmall.service.payMent.PaymentProviderError
import top.foxball.shopmall.service.payMent.PaymentProviderException
import top.foxball.shopmall.service.payMent.PaymentQueryRequest
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.stripe.StripeCheckoutSession
import top.foxball.shopmall.service.payMent.stripe.StripeProperties
import top.foxball.shopmall.service.payMent.stripe.StripeService
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.time.Clock
import java.time.Instant

/**
 * 订单与 Stripe Checkout Session 的协调器。
 *
 * 数据库读写使用短事务；创建和查询 Stripe 会话始终发生在事务之外，避免外部网络调用占用订单锁。
 */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderCheckoutServiceImpl(
    private val orderRepository: OrderRepository,
    private val stripeService: StripeService,
    private val stripeProperties: StripeProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    private val outboxRepository: OutboxEventRepository,
    private val alipayOrders: AlipayOrderPaymentService? = null,
) : OrderCheckoutService {
    private val transactions = TransactionTemplate(transactionManager)

    override fun openCheckout(customerId: Long, orderNo: String): OrderCheckoutView =
        openCheckout(customerId, orderNo, false)

    override fun openCheckout(customerId: Long, orderNo: String, mobile: Boolean): OrderCheckoutView {
        val candidate = requireNotNull(transactions.execute {
            val order = orderRepository.findByOrderNoAndCustomerId(orderNo, customerId)
                ?: orderRepository.findByOrderNo(orderNo)
                    ?.takeIf { it.status != OrderStatus.DELETED }
                    ?.also {
                        if (it.customerId != customerId) {
                            throw ForbiddenException("只能访问自己的订单")
                        }
                    }
                ?: throw OrderNotFoundException()
            if (order.paymentStatus == OrderPaymentStatus.PROCESSING) {
                throw OrderStatusException("付款正在处理中，请等待支付结果")
            }
            if (order.status != OrderStatus.PENDING_PAYMENT || order.paymentStatus != OrderPaymentStatus.PENDING_PAYMENT) {
                throw OrderStatusException("当前订单不可发起支付")
            }
            val expiresAt = requireNotNull(order.expiresAt) { "待支付订单必须设置支付截止时间" }
            if (!expiresAt.isAfter(clock.instant())) {
                throw OrderStatusException("订单已超时，无法发起支付")
            }
            CheckoutCandidate(
                orderId = requireNotNull(order.id),
                orderNo = order.orderNo,
                totalAmount = order.totalAmount,
                currency = order.currency,
                expiresAt = expiresAt,
                sessionId = order.stripeCheckoutSessionId,
                paymentProvider = order.effectivePaymentProvider,
            )
        })
        if (candidate.paymentProvider == "alipay") {
            return requireNotNull(alipayOrders).openCheckout(customerId, orderNo, mobile)
        }
        candidate.sessionId?.let { return reuseCheckout(candidate, it) }

        val plan = requireNotNull(transactions.execute {
            val current = orderRepository.lockById(candidate.orderId) ?: throw OrderNotFoundException()
            val now = clock.instant()
            if (current.status != OrderStatus.PENDING_PAYMENT || current.paymentStatus != OrderPaymentStatus.PENDING_PAYMENT ||
                !now.isBefore(candidate.expiresAt)
            ) throw OrderStatusException("订单状态已变化，无法创建支付会话")
            current.stripeCheckoutSessionId?.let { return@execute CheckoutCreation(sessionId = it) }
            val stored = outboxRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "ORDER", candidate.orderId, CHECKOUT_CREATION,
            )
            if (stored != null) {
                val parameters = mapper.readTree(stored.payload)
                return@execute CheckoutCreation(
                    expiresAt = Instant.parse(parameters.required("expiresAt").asString()),
                    storefrontBaseUrl = parameters.required("storefrontBaseUrl").asString(),
                )
            }
            val expiresAt = candidate.expiresAt.coerceIn(
                now.plusSeconds(30 * 60 + 30L), now.plusSeconds(24 * 60 * 60 - 30L),
            )
            val storefrontBaseUrl = stripeProperties.checkout.storefrontBaseUrl.toString().trimEnd('/')
            outboxRepository.save(
                OutboxEvent(
                    aggregateType = "ORDER", aggregateId = candidate.orderId, eventType = CHECKOUT_CREATION,
                    payload = mapper.writeValueAsString(
                        mapOf("expiresAt" to expiresAt.toString(), "storefrontBaseUrl" to storefrontBaseUrl),
                    ),
                    status = OutboxEvent.Status.ACKNOWLEDGED, acknowledgedAt = now,
                ),
            )
            CheckoutCreation(expiresAt = expiresAt, storefrontBaseUrl = storefrontBaseUrl)
        })
        plan.sessionId?.let { return reuseCheckout(candidate, it) }
        val storefrontBaseUrl = requireNotNull(plan.storefrontBaseUrl)
        val transaction = stripeService.createPayment(
            PaymentCreateRequest(
                merchantPaymentId = candidate.orderNo,
                amount = PaymentAmount(candidate.totalAmount, candidate.currency),
                idempotencyKey = "${candidate.orderNo}:checkout-session",
                description = "Order ${candidate.orderNo}",
                returnUrl = URI.create(
                    "$storefrontBaseUrl/orders/${candidate.orderNo}/payment/result?session_id=%7BCHECKOUT_SESSION_ID%7D",
                ),
                cancelUrl = URI.create("$storefrontBaseUrl/orders/${candidate.orderNo}/payment/cancelled"),
                expiresAt = plan.expiresAt,
                metadata = mapOf("orderNo" to candidate.orderNo),
            ),
        )
        val sessionId = requireNotNull(transaction.checkoutReference) {
            "Stripe Checkout payment did not return a session reference"
        }
        val binding = requireNotNull(transactions.execute {
            val current = orderRepository.lockById(candidate.orderId)
                ?: return@execute CheckoutBinding()
            val boundSessionId = current.stripeCheckoutSessionId
            val unpaid = current.status == OrderStatus.PENDING_PAYMENT &&
                current.paymentStatus == OrderPaymentStatus.PENDING_PAYMENT
            val canOpen = unpaid && current.expiresAt?.isAfter(clock.instant()) == true

            if (boundSessionId == null && unpaid && current.paymentIntentId == null) {
                check(orderRepository.attachStripeCheckoutSession(candidate.orderId, sessionId, transaction.providerPaymentId) == 1)
                // 到期时保留会话引用，让超时任务可以重试关闭 Stripe 会话。
                return@execute CheckoutBinding(sessionId, canOpen, expireCreatedSession = !canOpen)
            }
            if (boundSessionId == null && current.status == OrderStatus.CANCELLED &&
                current.paymentStatus == OrderPaymentStatus.CANCELLED && current.paymentIntentId == null
            ) {
                // 取消先提交时，会话从未对客户公开。保留引用供补偿任务重试。
                current.stripeCheckoutSessionId = sessionId
                current.paymentIntentId = transaction.providerPaymentId
                current.paymentCancellationPending = true
                return@execute CheckoutBinding(sessionId)
            }

            CheckoutBinding(boundSessionId, canOpen, expireCreatedSession = boundSessionId != sessionId)
        })
        if (binding.expireCreatedSession) {
            val session = expireAndReadCheckout(stripeService, sessionId)
            check(session.id == sessionId && session.status == "expired" && session.paymentStatus != "paid") {
                "Unable to expire unused Stripe Checkout Session"
            }
        }
        val winnerSessionId = binding.sessionId?.takeIf { binding.canOpen }
            ?: throw OrderStatusException("订单状态已变化，无法创建支付会话")
        return reuseCheckout(candidate, winnerSessionId)
    }

    private fun reuseCheckout(candidate: CheckoutCandidate, sessionId: String): OrderCheckoutView {
        val session = stripeService.retrieveCheckoutSession(sessionId)
        if (session.id != sessionId || session.status != "open" || session.paymentStatus == "paid" || session.url.isNullOrBlank() ||
            session.expiresAt?.isAfter(clock.instant()) == false
        ) {
            throw OrderStatusException("当前支付会话不可继续使用")
        }
        return requireNotNull(transactions.execute {
            val order = orderRepository.lockById(candidate.orderId)
            val expiresAt = order?.expiresAt?.let { minOf(it, session.expiresAt ?: it) }
            if (order == null || expiresAt == null || !expiresAt.isAfter(clock.instant()) ||
                order.status != OrderStatus.PENDING_PAYMENT || order.paymentStatus != OrderPaymentStatus.PENDING_PAYMENT ||
                order.stripeCheckoutSessionId != sessionId
            ) throw OrderStatusException("订单状态已变化，无法继续支付")
            session.paymentIntentId?.let { orderRepository.attachPaymentIntentToStripeCheckoutSession(sessionId, it) }
            OrderCheckoutView(candidate.orderNo, OrderStatus.PENDING_PAYMENT, session.url, expiresAt, currency = candidate.currency)
        })
    }

    private data class CheckoutCandidate(
        val orderId: Long,
        val orderNo: String,
        val totalAmount: java.math.BigDecimal,
        val currency: String,
        val expiresAt: Instant,
        val sessionId: String?,
        val paymentProvider: String,
    )

    private data class CheckoutBinding(
        val sessionId: String? = null,
        val canOpen: Boolean = false,
        val expireCreatedSession: Boolean = true,
    )

    private data class CheckoutCreation(
        val sessionId: String? = null, val expiresAt: Instant? = null, val storefrontBaseUrl: String? = null,
    )

    private companion object {
        const val CHECKOUT_CREATION = "STRIPE_CHECKOUT_CREATION"
        val mapper = JsonMapper()
    }
}

internal data class CheckoutPaymentReference(val sessionId: String?, val paymentIntentId: String?, val alipay: Boolean = false)

internal fun OrderEntity.checkoutPaymentReference() =
    CheckoutPaymentReference(stripeCheckoutSessionId, paymentIntentId)

/** 库存释放前，确认渠道支付已结束且未收款。 */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CheckoutCancellationGuard(
    private val stripeService: StripeService,
    private val paymentService: OrderPaymentService,
) {
    fun canRelease(orderId: Long, sessionId: String?, paymentIntentId: String?): Boolean {
        val session = sessionId?.let(stripeService::retrieveCheckoutSession)
        check(session == null || session.id == sessionId) { "Checkout Session mismatch" }
        check(paymentIntentId == null || session?.paymentIntentId == null || paymentIntentId == session.paymentIntentId) {
            "Checkout PaymentIntent mismatch"
        }
        val intentId = session?.paymentIntentId ?: paymentIntentId
        val payment = intentId?.let { stripeService.queryPayment(PaymentQueryRequest(it)) }
        check(payment == null || payment.providerPaymentId == intentId) { "PaymentIntent mismatch" }
        if (session?.paymentStatus == "paid" || session?.status == "complete" ||
            payment?.status == PaymentStatus.SUCCEEDED || payment?.status == PaymentStatus.PROCESSING ||
            payment?.rawStatus == "requires_action"
        ) {
            paymentService.reconcilePayment(orderId)
            return false
        }

        if (session != null) {
            val closed = if (session.status == "open") expireAndReadCheckout(stripeService, session.id) else session
            check(closed.id == session.id) { "Checkout Session mismatch" }
            val finalIntentId = closed.paymentIntentId ?: intentId
            check(intentId == null || finalIntentId == intentId) { "Checkout PaymentIntent changed during expiration" }
            val finalPayment = if (session === closed) payment else finalIntentId?.let {
                stripeService.queryPayment(PaymentQueryRequest(it))
            }
            check(finalPayment == null || finalPayment.providerPaymentId == finalIntentId) { "PaymentIntent mismatch" }
            if (closed.paymentStatus == "paid" || closed.status == "complete" ||
                finalPayment?.status == PaymentStatus.SUCCEEDED || finalPayment?.status == PaymentStatus.PROCESSING ||
                finalPayment?.rawStatus == "requires_action"
            ) {
                paymentService.reconcilePayment(orderId)
                return false
            }
            return closed.status == "expired" && closed.paymentStatus == "unpaid" &&
                (finalPayment == null || finalPayment.status == PaymentStatus.CANCELLED ||
                    finalPayment.rawStatus in setOf("requires_payment_method", "requires_confirmation"))
        }
        if (intentId == null || payment?.status == PaymentStatus.CANCELLED) return true

        // 兼容仍保存独立 PaymentIntent 的历史订单。
        try {
            stripeService.cancelPayment(PaymentCancelRequest(intentId, "order-$orderId:cancel-payment"))
        } catch (ex: PaymentProviderException) {
            val current = stripeService.queryPayment(PaymentQueryRequest(intentId))
            check(current.providerPaymentId == intentId) { "PaymentIntent mismatch" }
            if (current.status != PaymentStatus.CANCELLED) {
                if (current.status == PaymentStatus.SUCCEEDED || current.status == PaymentStatus.PROCESSING ||
                    current.rawStatus == "requires_action"
                ) {
                    paymentService.reconcilePayment(orderId)
                    return false
                }
                throw ex
            }
            return true
        }
        val current = stripeService.queryPayment(PaymentQueryRequest(intentId))
        check(current.providerPaymentId == intentId) { "PaymentIntent mismatch" }
        if (current.status == PaymentStatus.SUCCEEDED || current.status == PaymentStatus.PROCESSING ||
            current.rawStatus == "requires_action"
        ) paymentService.reconcilePayment(orderId)
        return current.status == PaymentStatus.CANCELLED
    }
}

private fun expireAndReadCheckout(stripeService: StripeService, sessionId: String): StripeCheckoutSession {
    val expireFailure = try {
        stripeService.expireCheckoutSession(sessionId)
        null
    } catch (ex: PaymentProviderException) {
        ex
    }
    val session = stripeService.retrieveCheckoutSession(sessionId)
    if (expireFailure != null && session.status == "open") throw expireFailure
    return session
}
