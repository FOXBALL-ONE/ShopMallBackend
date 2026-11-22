package top.foxball.shopmall.service.impl

import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PostConstruct
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.AlipayWebhookEvent
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.repository.AlipayWebhookEventRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.AdminOrderPaymentView
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderCheckoutView
import top.foxball.shopmall.service.OrderRefundDetailView
import top.foxball.shopmall.service.OrderRefundStatusView
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.PaymentRefundNotice
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.alipay.AlipayGateway
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.service.payMent.alipay.AlipayTrade
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat

@Service
class AlipayOrderPaymentService(
    private val orders: OrderRepository,
    private val items: OrderItemRepository,
    private val notices: AlipayWebhookEventRepository,
    private val inventory: PaymentInventoryService,
    private val events: DomainEventPublisher,
    private val properties: AlipayProperties,
    private val gateways: ObjectProvider<AlipayGateway>,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    private val metrics: MeterRegistry? = null,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val messageMapper = JsonMapper.builder().build()

    @PostConstruct
    fun registerPendingOrdersGauge() {
        if (!properties.enabled) return
        metrics?.gauge("shopmall.payment.alipay.pending", orders) { repository ->
            repository.countByPaymentProviderAndAlipayStartedAtIsNotNullAndPaymentStatusIn("alipay", UNSETTLED).toDouble()
        }
    }

    fun openCheckout(customerId: Long, orderNo: String, mobile: Boolean): OrderCheckoutView {
        val gateway = gateway()
        if (!properties.checkoutEnabled || (mobile && !properties.wapEnabled)) {
            throw OrderStatusException("当前设备暂不可使用支付宝收银台")
        }
        val order = requireNotNull(transactions.execute {
            val current = orders.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
            if (current.status == OrderStatus.DELETED) throw OrderNotFoundException()
            if (current.customerId != customerId) throw ForbiddenException("只能访问自己的订单")
            if (!current.canOpenCheckout()) throw OrderStatusException("当前订单不可发起支付宝支付")
            val now = now()
            val orderDeadline = requireNotNull(current.expiresAt)
            if (current.alipayStartedAt == null) {
                current.alipayStartedAt = now
                current.alipayExpiresAt = LocalDateTime.ofInstant(orderDeadline, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
                current.alipayAppId = properties.appId
                current.alipaySellerId = properties.sellerId
                current.paymentRevision += 1
            }
            requireMerchant(current)
            current
        })
        if (order.alipayTradeNo != null) {
            val trade = gateway.query(orderNo) ?: throw OrderStatusException("支付宝交易正在确认")
            if (!tradeMatches(order, trade)) throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
            if (trade.status != WAIT_BUYER_PAY) {
                observe(order, trade)
                throw OrderStatusException("当前支付宝交易已结束")
            }
        }
        val deadline = requireNotNull(order.alipayExpiresAt)
        val url = gateway.createCheckout(orderNo, order.totalAmount, deadline, mobile)
        val result = transactions.execute {
            val current = orders.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
            if (!current.canOpenCheckout() || current.paymentRevision != order.paymentRevision ||
                !deadline.isAfter(now()) || !properties.checkoutEnabled
            ) throw OrderStatusException("订单状态已变化，请获取最新支付状态")
            OrderCheckoutView(orderNo, current.status, url.toASCIIString(), requireNotNull(current.expiresAt), "alipay", "CNY")
        }
        return requireNotNull(result)
    }

    fun acceptWebhook(fields: Map<String, String>): Boolean {
        val gateway = gateways.ifAvailable ?: return false
        if (fields["sign_type"] != "RSA2" || fields["sign"].isNullOrBlank() ||
            fields["charset"]?.equals("UTF-8", ignoreCase = true) == false || !gateway.verifyNotification(fields)
        ) {
            recordMetric("signature_rejected")
            return false
        }
        val appId = fields["app_id"]?.takeIf { it == properties.appId } ?: return false
        val notifyId = fields["notify_id"]?.takeIf(NOTIFY_ID::matches) ?: return false
        return applyVerifiedNotification(fields, appId, "$appId:$notifyId")
    }

    /**
     * 处理 WebSocket 长连接「From 蚂蚁」交易消息。消息报文的验签、通道安全已由 AlipayMsgClient/SDK 完成，
     * 此处不再 rsaCheckV1，仅做身份/金额/币种核对并以 msgId 幂等入账，复用异步通知的同一套事务与入账逻辑。
     */
    fun acceptTradeMessage(msgId: String, bizContent: String): Boolean {
        gateways.ifAvailable ?: return false
        val id = msgId.takeIf(MSG_ID::matches) ?: return false
        val fields = parseMessageFields(bizContent) ?: return false
        fields["app_id"]?.let { if (it != properties.appId) return false }
        return applyVerifiedNotification(fields, properties.appId, "${properties.appId}:msg:$id")
    }

    private fun parseMessageFields(bizContent: String): Map<String, String>? = runCatching {
        val raw: Map<String, Any?> = messageMapper.readValue(bizContent, MESSAGE_MAP_TYPE)
        buildMap {
            raw.forEach { (name, value) ->
                if (value != null && value !is Map<*, *> && value !is Collection<*>) put(name, value.toString())
            }
        }
    }.getOrNull()

    private fun applyVerifiedNotification(fields: Map<String, String>, appId: String, key: String): Boolean {
        val sellerId = fields["seller_id"]
        if (sellerId != null && sellerId != properties.sellerId) return false
        if (CURRENCY_FIELDS.any { fields[it]?.let { value -> value != "CNY" } == true }) return false
        val orderNo = fields["out_trade_no"]?.takeIf(ORDER_NO::matches) ?: return false
        val tradeNo = fields["trade_no"]?.takeIf(TRADE_NO::matches) ?: return false
        val tradeStatus = fields["trade_status"]?.takeIf { it in TRADE_STATES } ?: return false
        val totalAmount = fields["total_amount"]?.takeIf(MONEY::matches)?.toBigDecimalOrNull()
            ?.takeIf { it.signum() > 0 } ?: return false
        val refundNo = fields["out_biz_no"]?.takeIf(REFUND_NO::matches)
        val refundNotice = !fields["gmt_refund"].isNullOrBlank() ||
            fields["refund_fee"]?.toBigDecimalOrNull()?.signum() == 1 || !fields["out_biz_no"].isNullOrBlank()
        val digest = MessageDigest.getInstance("SHA-256")
        fields.toSortedMap().forEach { (name, value) ->
            if (name !in setOf("sign", "notify_time")) {
                digest.update("${name.length}:$name${value.length}:$value".toByteArray(Charsets.UTF_8))
            }
        }
        val noticeDigest = HexFormat.of().formatHex(digest.digest())
        return transactions.execute {
            val order = orders.lockByOrderNo(orderNo) ?: return@execute false
            val existing = notices.findById(key).orElse(null)
            if (existing != null) return@execute existing.noticeDigest == noticeDigest
            if (order.alipayStartedAt == null || order.effectivePaymentProvider != "alipay" || order.currency != "CNY" ||
                order.alipayAppId != appId || order.alipaySellerId != properties.sellerId ||
                (order.alipayTradeNo != null && order.alipayTradeNo != tradeNo)
            ) return@execute false
            if (order.totalAmount.compareTo(totalAmount) != 0) {
                recordMetric("amount_mismatch")
                return@execute false
            }
            val direct = sellerId != null && tradeStatus in PAID_STATES && !refundNotice &&
                order.alipayClosedObservedAt == null && order.alipayRefundObservedAt == null
            notices.saveAndFlush(
                AlipayWebhookEvent(
                    key, orderNo, tradeNo, tradeStatus, totalAmount, noticeDigest,
                    if (direct) "APPLIED" else "RECONCILE", now(),
                ),
            )
            if (direct) {
                applyCollected(order, tradeNo, tradeStatus)
            } else {
                if (tradeStatus == TRADE_CLOSED) order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
                if (refundNotice) {
                    order.alipayRefundObservedAt = order.alipayRefundObservedAt ?: now()
                    if (refundNo != null) order.alipayObservedRefundNo = refundNo
                }
                order.alipayNoticePendingAt = now()
                order.paymentRevision += 1
                val orderId = requireNotNull(order.id)
                events.publishInTx("ORDER", orderId, "PAYMENT_RECONCILE", """{"orderId":$orderId}""")
            }
            true
        } == true
    }

    fun reconcile(orderId: Long) {
        val order = transactions.execute {
            val current = orders.lockById(orderId) ?: return@execute null
            if (current.effectivePaymentProvider != "alipay" || current.alipayStartedAt == null) return@execute null
            val now = now()
            if (current.alipayNextReconcileAt?.isAfter(now) == true) return@execute null
            current.alipayNextReconcileAt = now.plusSeconds(properties.reconcileIntervalSeconds)
            // 退款复核与取消待支付走各自分支，不计入查单次数；仅"待支付订单的查单确认"受最多轮询次数限制。
            val willQueryStatus = current.paymentStatus != OrderPaymentStatus.REFUNDING &&
                !(current.alipayRefundObservedAt == null && current.alipayCancellationRequestedAt != null &&
                    current.status == OrderStatus.PENDING_PAYMENT)
            if (willQueryStatus && current.status == OrderStatus.PENDING_PAYMENT) {
                if (current.alipayReconcileAttempts >= properties.maxReconcileAttempts) {
                    // 超过最大轮询次数仍未确认收款：停止查单，保留订单待支付交由超时流程处理关单。
                    current.paymentReconcileError = POLL_EXHAUSTED
                    return@execute null
                }
                current.alipayReconcileAttempts += 1
            }
            current
        } ?: return
        if (order.paymentStatus == OrderPaymentStatus.REFUNDING) {
            reconcileRefund(orderId)
        } else if (order.alipayRefundObservedAt == null &&
            order.alipayCancellationRequestedAt != null && order.status == OrderStatus.PENDING_PAYMENT
        ) {
            cancelUnpaid(orderId, order.alipayCancellationReason, timeout = order.alipayCancellationReason == TIMEOUT)
        } else {
            requireMerchant(order)
            val trade = gateway().query(order.orderNo)
            observe(order, trade)
        }
    }

    fun queryPayment(order: OrderEntity, synchronize: Boolean): AdminOrderPaymentView {
        if (order.alipayStartedAt == null) throw OrderStatusException("订单尚未发起支付宝支付")
        requireMerchant(order)
        var candidate = order
        var trade = gateway().query(order.orderNo)
        if (synchronize && !observe(candidate, trade)) {
            candidate = orders.findById(requireNotNull(order.id)).orElseThrow()
            requireMerchant(candidate)
            trade = gateway().query(candidate.orderNo)
            if (!observe(candidate, trade)) {
                throw OrderStatusException("订单支付状态已变化，请重新核验")
            }
        }
        val current = if (synchronize) orders.findById(requireNotNull(order.id)).orElseThrow() else order
        return AdminOrderPaymentView(
            orderNo = current.orderNo,
            orderStatus = current.status,
            paymentStatus = current.paymentStatus,
            provider = PaymentProviderId("alipay"),
            providerStatus = when (trade?.status) {
                in PAID_STATES -> PaymentStatus.SUCCEEDED
                WAIT_BUYER_PAY -> PaymentStatus.PENDING
                else -> PaymentStatus.UNKNOWN
            },
            querySource = AdminOrderPaymentQuerySource.ALIPAY_TRADE,
            paymentIntentId = null,
            checkoutSessionId = null,
            paymentIntentStatus = null,
            checkoutSessionStatus = null,
            checkoutPaymentStatus = null,
            amount = trade?.totalAmount?.takeIf { it.signum() > 0 }?.let { PaymentAmount(it, "CNY") },
            amountMatchesOrder = trade?.let { tradeMatches(current, it) },
            failureCode = if (trade == null) "TRADE_NOT_EXIST" else current.paymentReconcileError,
            failureMessage = null,
            providerTradeNo = trade?.tradeNo ?: current.alipayTradeNo,
            merchantTradeNo = current.orderNo,
            rawStatus = trade?.status,
        )
    }

    fun cancelUnpaid(orderId: Long, reason: String?, timeout: Boolean): Boolean {
        val candidate = transactions.execute {
            val order = orders.lockById(orderId) ?: return@execute null
            if (order.effectivePaymentProvider != "alipay" || order.status != OrderStatus.PENDING_PAYMENT ||
                order.paymentStatus !in UNCOLLECTED || (timeout && order.expiresAt?.isAfter(clock.instant()) != false)
            ) return@execute null
            if (order.alipayStartedAt == null) {
                applyCancelled(order, if (timeout) TIMEOUT else reason)
                return@execute null
            }
            requireMerchant(order)
            if (order.alipayCancellationRequestedAt == null) {
                order.alipayCancellationRequestedAt = now()
                order.alipayCancellationReason = if (timeout) TIMEOUT else reason
                order.paymentCancellationPending = true
                order.paymentRevision += 1
            }
            order
        } ?: return orders.findStatusById(orderId) == OrderStatus.CANCELLED

        val gateway = gateway()
        var trade = gateway.query(candidate.orderNo)
        if (trade != null && !tradeMatches(candidate, trade)) {
            throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
        }
        var confirmedUnpaid = candidate.alipayUnpaidCloseConfirmedAt != null
        if (trade?.status == WAIT_BUYER_PAY && candidate.alipayRefundObservedAt == null &&
            candidate.alipayClosedObservedAt == null
        ) {
            val expectedTradeNo = requireNotNull(trade).tradeNo
            val closed = try {
                gateway.close(candidate.orderNo, expectedTradeNo)
            } catch (ex: RuntimeException) {
                recordMetric("close_failed")
                val refreshedTrade = gateway.query(candidate.orderNo)
                if (refreshedTrade?.status in PAID_STATES || refreshedTrade?.status == TRADE_CLOSED) {
                    observe(candidate, refreshedTrade)
                    return false
                }
                throw ex
            }
            if (closed) {
                transactions.executeWithoutResult {
                    val current = orders.lockById(orderId) ?: return@executeWithoutResult
                    if (current.status == OrderStatus.PENDING_PAYMENT && current.alipayCancellationRequestedAt != null) {
                        current.alipayUnpaidCloseConfirmedAt = now()
                        current.alipayTradeNo = current.alipayTradeNo ?: expectedTradeNo
                    }
                }
                confirmedUnpaid = true
            }
            trade = gateway.query(candidate.orderNo)
        }
        val noTradeAfterExpiry = properties.gatewayExpiryVerified && trade == null && candidate.alipayTradeNo == null &&
            candidate.alipayClosedObservedAt == null && candidate.alipayRefundObservedAt == null &&
            candidate.alipayNotFoundObservedAt?.plusSeconds(properties.reconcileIntervalSeconds)?.isBefore(now()) == true &&
            candidate.alipayExpiresAt?.plusMinutes(NOT_FOUND_GRACE_MINUTES)?.isBefore(now()) == true
        val closedUnpaid = trade?.status == TRADE_CLOSED && confirmedUnpaid && trade.paidAt == null &&
            candidate.alipayRefundObservedAt == null
        if (closedUnpaid || noTradeAfterExpiry) {
            transactions.executeWithoutResult {
                val current = orders.lockById(orderId) ?: return@executeWithoutResult
                if (current.status != OrderStatus.PENDING_PAYMENT || current.paymentStatus !in UNCOLLECTED ||
                    current.paymentRevision != candidate.paymentRevision
                ) return@executeWithoutResult
                if (trade != null && !tradeMatches(current, trade)) throw OrderStatusException("支付宝关单结果与订单不匹配")
                applyCancelled(current, current.alipayCancellationReason)
            }
        } else {
            observe(candidate, trade)
        }
        return orders.findStatusById(orderId) == OrderStatus.CANCELLED
    }

    fun reconcileRefund(orderId: Long, expectedAttemptKey: String? = null, submit: Boolean = true) {
        val candidate = orders.findById(orderId).orElse(null) ?: return
        if (candidate.paymentStatus != OrderPaymentStatus.REFUNDING ||
            (expectedAttemptKey != null && expectedAttemptKey != candidate.refundAttemptKey)
        ) return
        requireMerchant(candidate)
        val attempt = requireNotNull(candidate.refundAttemptKey)
        val tradeNo = requireNotNull(candidate.alipayTradeNo)
        val expected = candidate.totalAmount - candidate.refundedAmount
        check(expected.signum() > 0)
        val gateway = gateway()
        var refundAmount = gateway.queryRefund(candidate.orderNo, attempt, tradeNo)
        if (refundAmount == null && submit) {
            if (candidate.status in CLOSED_ORDERS) recordMetric("compensation_requested")
            gateway.refund(candidate.orderNo, attempt, expected, tradeNo)
            refundAmount = gateway.queryRefund(candidate.orderNo, attempt, tradeNo)
        }
        if (refundAmount == null) return
        if (refundAmount.compareTo(expected) != 0) throw OrderStatusException("支付宝退款金额与本次申请不匹配")
        transactions.executeWithoutResult {
            val order = orders.lockById(orderId) ?: return@executeWithoutResult
            if (order.paymentStatus != OrderPaymentStatus.REFUNDING || order.refundAttemptKey != attempt ||
                order.alipayTradeNo != tradeNo || order.totalAmount.subtract(order.refundedAmount).compareTo(expected) != 0
            ) return@executeWithoutResult
            applyConfirmedRefund(order, attempt, tradeNo, expected)
        }
    }

    fun queryRefund(order: OrderEntity): OrderRefundStatusView {
        val orderId = requireNotNull(order.id)
        if (order.refundAttemptKey == null) throw OrderStatusException("当前订单没有可查询的支付宝退款")
        reconcileRefund(orderId, submit = false)
        val current = orders.findById(orderId).orElseThrow()
        val refundStatus = when (current.paymentStatus) {
            OrderPaymentStatus.REFUNDED -> "SUCCEEDED"
            OrderPaymentStatus.REFUND_FAILED -> "FAILED"
            else -> "PENDING"
        }
        val amount = current.refundedAmount.takeIf { it.signum() > 0 }?.let { PaymentAmount(it, "CNY") }
        return OrderRefundStatusView(
            current.orderNo, current.status, current.paymentStatus, null, refundStatus, amount,
            amount?.value?.compareTo(current.totalAmount)?.let { it == 0 },
            current.refundedAmount, if (refundStatus == "PENDING") BigDecimal.ZERO else current.totalAmount - current.refundedAmount,
            amount?.let { listOf(OrderRefundDetailView(null, refundStatus, it, current.refundAttemptKey)) }.orEmpty(),
            current.refundAttemptKey, "alipay",
        )
    }

    private fun applyConfirmedRefund(order: OrderEntity, attempt: String, tradeNo: String, amount: BigDecimal) {
        val orderId = requireNotNull(order.id)
        val cancelled = order.status in CLOSED_ORDERS
        val wasCollected = order.paidAt != null && order.refundPreviousStatus != OrderStatus.REFUNDED
        order.alipayTradeNo = tradeNo
        order.refundAttemptKey = attempt
        order.refundedAmount = order.totalAmount
        order.refundedAt = now()
        order.paymentStatus = OrderPaymentStatus.REFUNDED
        order.paymentCancellationPending = false
        order.alipayCancellationRequestedAt = null
        order.alipayCancellationReason = null
        order.alipayNoticePendingAt = null
        if (!cancelled) order.status = OrderStatus.REFUNDED
        finish(order)
        val notice = PaymentRefundNotice(
            orderId, attempt, PaymentRefund(attempt, tradeNo, PaymentAmount(amount, "CNY"), PaymentRefundStatus.SUCCEEDED),
            order.refundRequestedAt, order.refundedAt, order.refundReason, order.refundReasonDetail,
        )
        events.publishInTx("ORDER", orderId, "REFUND_CONFIRMED", PaymentRefundNoticeCodec.encode(notice))
        if (!cancelled) {
            inventory.applyFullRefund(order, wasCollected)
            events.publishInTx("ORDER", orderId, "REFUNDED", """{"orderId":$orderId}""")
        }
    }

    private fun observe(candidate: OrderEntity, trade: AlipayTrade?): Boolean {
        val refundAttempt = candidate.alipayObservedRefundNo?.takeIf {
            trade != null && tradeMatches(candidate, trade) && trade.status == TRADE_CLOSED &&
                candidate.paymentStatus !in setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUNDED)
        }
        val refundAmount = refundAttempt?.let { gateway().queryRefund(candidate.orderNo, it, requireNotNull(trade).tradeNo) }
        return transactions.execute {
            val order = orders.lockById(requireNotNull(candidate.id)) ?: return@execute false
            if (order.paymentRevision != candidate.paymentRevision) return@execute false
            if (trade != null && !tradeMatches(order, trade)) throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
            when (trade?.status) {
                in PAID_STATES -> {
                    if (order.alipayRefundObservedAt != null && order.paymentStatus != OrderPaymentStatus.REFUNDED) {
                        finish(order, "ALIPAY_REFUND_REVIEW")
                    } else {
                        order.alipayNoticePendingAt = null
                        applyCollected(order, requireNotNull(trade).tradeNo, trade.status)
                    }
                }
                TRADE_CLOSED -> {
                    order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
                    if (refundAttempt != null && refundAmount?.compareTo(order.totalAmount) == 0) {
                        applyConfirmedRefund(order, refundAttempt, requireNotNull(trade).tradeNo, order.totalAmount)
                        return@execute true
                    }
                    if (refundAttempt == null || refundAmount != null) order.alipayNoticePendingAt = null
                    val closed = order.paymentStatus == OrderPaymentStatus.CANCELLED && order.alipayUnpaidCloseConfirmedAt != null
                    finish(order, if (closed || order.paymentStatus == OrderPaymentStatus.REFUNDED) null else "ALIPAY_CLOSED_REVIEW")
                }
                WAIT_BUYER_PAY -> {
                    order.alipayTradeNo = requireNotNull(trade).tradeNo
                    finish(order, order.paymentReconcileError)
                }
                null -> {
                    val observedAt = now()
                    if (order.alipayTradeNo == null &&
                        order.alipayExpiresAt?.plusMinutes(NOT_FOUND_GRACE_MINUTES)?.isBefore(observedAt) == true
                    ) order.alipayNotFoundObservedAt = order.alipayNotFoundObservedAt ?: observedAt
                    finish(order, order.paymentReconcileError)
                }
                else -> throw OrderStatusException("未识别的支付宝交易状态")
            }
            true
        } == true
    }

    private fun applyCollected(order: OrderEntity, tradeNo: String, tradeStatus: String) {
        if (order.alipayTradeNo == tradeNo && order.paymentStatus !in UNCOLLECTED &&
            order.paymentStatus != OrderPaymentStatus.CANCELLED
        ) return
        order.alipayTradeNo = tradeNo
        order.alipayCancellationRequestedAt = null
        order.alipayCancellationReason = null
        order.alipayNoticePendingAt = null
        finish(order)
        if (recordOrderCollection(order, clock.instant(), orders, items, inventory, events)) return
        val needsCompensation = order.status == OrderStatus.CANCELLED ||
            (order.status == OrderStatus.DELETED && order.deletedPreviousStatus == OrderStatus.CANCELLED)
        if (!needsCompensation || order.paymentStatus !in setOf(OrderPaymentStatus.CANCELLED, OrderPaymentStatus.PAID)) return
        order.refundPreviousStatus = order.status
        order.refundPreviousPaymentStatus = order.paymentStatus
        val refundNo = order.refundAttemptKey ?: "${order.orderNo}-cancel"
        order.refundAttemptKey = refundNo
        order.refundRequestedAt = now()
        order.paymentCancellationPending = true
        if (tradeStatus == TRADE_FINISHED) {
            order.paymentStatus = OrderPaymentStatus.REFUND_FAILED
            finish(order, "ALIPAY_REFUND_WINDOW_CLOSED")
        } else {
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            val orderId = requireNotNull(order.id)
            events.publishInTx("ORDER", orderId, "PAYMENT_CONFLICT_REFUND", """{"orderId":$orderId,"refundAttemptKey":"$refundNo"}""")
        }
    }

    private fun applyCancelled(order: OrderEntity, reason: String?) {
        val orderId = requireNotNull(order.id)
        order.status = OrderStatus.CANCELLED
        order.paymentStatus = OrderPaymentStatus.CANCELLED
        order.cancelledAt = clock.instant()
        order.cancelReason = reason
        order.paymentCancellationPending = false
        order.alipayCancellationRequestedAt = null
        order.alipayCancellationReason = null
        order.alipayNoticePendingAt = null
        finish(order)
        items.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
            inventory.account(order, it, PaymentInventoryOperation.RESTOCK)
        }
        if (reason == TIMEOUT) events.publishInTx("ORDER", orderId, "TIMEOUT", """{"orderId":$orderId}""")
        events.publishInTx("ORDER", orderId, "CANCELLED", """{"orderId":$orderId}""")
    }

    private fun finish(order: OrderEntity, error: String? = null) {
        order.paymentRevision += 1
        order.paymentReconciledAt = LocalDateTime.now(clock)
        order.paymentReconcileError = error
        orders.saveAndFlush(order)
    }

    private fun requireMerchant(order: OrderEntity) {
        if (order.effectivePaymentProvider != "alipay" || order.currency != "CNY" ||
            order.alipayAppId != properties.appId || order.alipaySellerId != properties.sellerId
        ) throw OrderStatusException("支付宝应用或收款商户与订单不匹配")
    }

    private fun tradeMatches(order: OrderEntity, trade: AlipayTrade): Boolean =
        trade.outTradeNo == order.orderNo && TRADE_NO.matches(trade.tradeNo) &&
            (order.alipayTradeNo == null || order.alipayTradeNo == trade.tradeNo) &&
            trade.currency == order.currency && trade.totalAmount.compareTo(order.totalAmount) == 0

    private fun OrderEntity.canOpenCheckout(): Boolean =
        effectivePaymentProvider == "alipay" && currency == "CNY" &&
            status == OrderStatus.PENDING_PAYMENT && paymentStatus == OrderPaymentStatus.PENDING_PAYMENT &&
            alipayCancellationRequestedAt == null && !paymentCancellationPending &&
            alipayClosedObservedAt == null && alipayRefundObservedAt == null && expiresAt?.isAfter(clock.instant()) == true

    private fun now(): LocalDateTime = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)

    private fun gateway(): AlipayGateway = gateways.ifAvailable ?: throw OrderStatusException("支付宝服务暂未启用")

    private fun recordMetric(result: String) {
        metrics?.counter("shopmall.payment.alipay.operations", "result", result)?.increment()
    }

    private companion object {
        const val NOT_FOUND_GRACE_MINUTES = 5L
        const val POLL_EXHAUSTED = "ALIPAY_POLL_EXHAUSTED"
        const val TIMEOUT = "PAYMENT_TIMEOUT"
        const val WAIT_BUYER_PAY = "WAIT_BUYER_PAY"
        const val TRADE_CLOSED = "TRADE_CLOSED"
        const val TRADE_FINISHED = "TRADE_FINISHED"
        val PAID_STATES = setOf("TRADE_SUCCESS", TRADE_FINISHED)
        val TRADE_STATES = PAID_STATES + setOf(WAIT_BUYER_PAY, TRADE_CLOSED)
        val UNCOLLECTED = setOf(OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING)
        val UNSETTLED = UNCOLLECTED + setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED)
        val CLOSED_ORDERS = setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
        val ORDER_NO = Regex("[0-9A-Za-z_-]{1,32}")
        val TRADE_NO = Regex("[0-9]{1,64}")
        val NOTIFY_ID = Regex("[0-9A-Za-z_-]{1,128}")
        val MSG_ID = Regex("[0-9A-Za-z_-]{1,120}")
        val MESSAGE_MAP_TYPE = object : TypeReference<Map<String, Any?>>() {}
        val REFUND_NO = Regex("[0-9A-Za-z_-]{1,64}")
        val MONEY = Regex("(0|[1-9][0-9]{0,9})(\\.[0-9]{1,2})?")
        val CURRENCY_FIELDS = setOf("currency", "trans_currency", "pay_currency", "settle_currency")
    }
}
