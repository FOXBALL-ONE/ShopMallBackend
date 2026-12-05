package top.foxball.shopmall.service.impl

import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PostConstruct
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.AlipayRefundAssociation
import top.foxball.shopmall.entity.jdbc.AlipayWebhookEvent
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.repository.AlipayRefundAssociationRepository
import top.foxball.shopmall.repository.AlipayWebhookEventRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.AdminOrderPaymentView
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderCheckoutView
import top.foxball.shopmall.service.OrderRefundDetailView
import top.foxball.shopmall.service.OrderRefundStatusView
import top.foxball.shopmall.service.PaymentInventoryOperation
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentRefundNotice
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import top.foxball.shopmall.service.PaymentSettlementEvidence
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import top.foxball.shopmall.service.payMent.PaymentStatus
import top.foxball.shopmall.service.payMent.alipay.AlipayGateway
import top.foxball.shopmall.service.payMent.alipay.AlipayGatewayException
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundQuery
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundRejectedException
import top.foxball.shopmall.service.payMent.alipay.AlipayTrade
import top.foxball.shopmall.service.payMent.alipay.parseAlipayPaymentTime
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat

@Service
class AlipayOrderPaymentService(
    private val orders: OrderRepository,
    private val adminAccess: AdminAccessService,
    private val items: OrderItemRepository,
    private val notices: AlipayWebhookEventRepository,
    private val outbox: OutboxEventRepository,
    private val taskAudit: PaymentTaskReplayAuditRepository,
    private val refundAssociations: AlipayRefundAssociationRepository,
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
        val refundReferences = listOfNotNull(fields["out_biz_no"], fields["out_request_no"]).filter(String::isNotBlank).distinct()
        val refundNo = refundReferences.singleOrNull()?.takeIf(REFUND_NO::matches)
        val closedWithPaymentEvidence = tradeStatus == TRADE_CLOSED &&
            (!fields["gmt_payment"].isNullOrBlank() ||
                PAYMENT_AMOUNT_FIELDS.any { fields[it]?.toBigDecimalOrNull()?.signum() == 1 })
        val refundNotice = !fields["gmt_refund"].isNullOrBlank() ||
            fields["refund_fee"]?.toBigDecimalOrNull()?.signum() == 1 || refundReferences.isNotEmpty() ||
            closedWithPaymentEvidence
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
                order.alipayRefundObservedAt == null &&
                (order.alipayClosedObservedAt == null || order.paymentStatus == OrderPaymentStatus.CANCELLED)
            notices.saveAndFlush(
                AlipayWebhookEvent(
                    key, orderNo, tradeNo, tradeStatus, totalAmount, noticeDigest,
                    if (direct) "APPLIED" else if (refundNotice && refundNo == null) "REFUND_UNKNOWN" else "RECONCILE",
                    now(),
                ),
            )
            if (refundNo != null) {
                val orderId = requireNotNull(order.id)
                associateRefund(orderId, tradeNo, refundNo)
            }
            if (direct) {
                val capturedAt = fields["gmt_payment"]?.let {
                    try {
                        parseAlipayPaymentTime(it)
                    } catch (_: java.time.DateTimeException) {
                        null
                    }
                }
                applyCollected(order, tradeNo, tradeStatus, capturedAt)
            } else if (order.paymentStatus != OrderPaymentStatus.REFUNDED &&
                (tradeStatus != WAIT_BUYER_PAY || refundNotice)
            ) {
                if (tradeStatus == TRADE_CLOSED) order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
                if (refundNotice) {
                    order.alipayRefundObservedAt = order.alipayRefundObservedAt ?: now()
                    // 历史通知只在订单上留下一个编号，保留它直到查证。新通知逐条保存关联。
                    if (order.alipayObservedRefundNo == null) order.alipayObservedRefundNo = refundNo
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
            if (current.paymentStatus == OrderPaymentStatus.REFUNDED) {
                current.alipayNoticePendingAt = null
                current.paymentCancellationPending = false
                return@execute null
            }
            val now = now()
            val watchingLatePayment = current.watchingLatePayment()
            if (!watchingLatePayment && current.paymentStatus == OrderPaymentStatus.CANCELLED &&
                current.cancelReason == CHANNEL_VERIFIED_UNPAID && current.alipayNoticePendingAt != null &&
                current.alipayNoticePendingAt == current.cancelledAt?.let { LocalDateTime.ofInstant(it, ZoneOffset.UTC) }
            ) {
                current.alipayNoticePendingAt = null
                return@execute null
            }
            if (current.alipayNextReconcileAt?.isAfter(now) == true) return@execute null
            val interval = if (watchingLatePayment) {
                maxOf(properties.reconcileIntervalSeconds, LATE_PAYMENT_POLL_SECONDS)
            } else {
                properties.reconcileIntervalSeconds
            }
            current.alipayNextReconcileAt = now.plusSeconds(interval)
            // 退款复核与取消待支付走各自分支，不计入查单次数；仅"待支付订单的查单确认"受最多轮询次数限制。
            val willQueryStatus = current.paymentStatus != OrderPaymentStatus.REFUNDING &&
                !(current.alipayRefundObservedAt == null && current.alipayCancellationRequestedAt != null &&
                    current.status == OrderStatus.PENDING_PAYMENT)
            if (willQueryStatus && current.status == OrderStatus.PENDING_PAYMENT &&
                current.alipayNoticePendingAt == null && current.expiresAt?.isAfter(clock.instant()) == true
            ) {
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
            // 同时收到渠道分笔退款时先核实分笔，避免本地申请按过时余额判断或再次提交。
            if (order.alipayNoticePendingAt != null || order.hasUnverifiedAlipayRefundEvidence()) {
                requireMerchant(order)
                observe(order, queryTrade(gateway(), order))
            }
            reconcileRefund(orderId)
        } else if (order.alipayRefundObservedAt == null &&
            order.alipayCancellationRequestedAt != null && order.status == OrderStatus.PENDING_PAYMENT
        ) {
            cancelUnpaid(orderId, order.alipayCancellationReason, timeout = order.alipayCancellationReason == TIMEOUT)
        } else {
            requireMerchant(order)
            val gateway = gateway()
            if (order.paymentStatus == OrderPaymentStatus.REFUND_FAILED && order.refundAttemptKey != null) {
                reconcileRefund(orderId, submit = false)
            }
            observe(order, queryTrade(gateway, order))
        }
    }

    fun queryPayment(order: OrderEntity, synchronize: Boolean): AdminOrderPaymentView {
        if (order.alipayStartedAt == null) throw OrderStatusException("订单尚未发起支付宝支付")
        requireMerchant(order)
        var candidate = order
        val gateway = gateway()
        var trade: AlipayTrade? = null
        val queryError = try {
            trade = if (synchronize) queryTrade(gateway, candidate) else gateway.query(candidate.orderNo)
            if (synchronize && !observe(candidate, trade)) {
                candidate = orders.findById(requireNotNull(order.id)).orElseThrow()
                requireMerchant(candidate)
                trade = queryTrade(gateway, candidate)
                if (!observe(candidate, trade)) {
                    throw OrderStatusException("订单支付状态已变化，请重新核验")
                }
            }
            null
        } catch (_: AlipayGatewayException) {
            trade = null
            QUERY_UNVERIFIED
        }
        val current = if (synchronize) orders.findById(requireNotNull(order.id)).orElseThrow() else order
        val amountMatchesOrder = trade?.let { tradeMatches(current, it) }
        val failureCode = when {
            queryError != null -> queryError
            amountMatchesOrder == false -> "ALIPAY_TRADE_MISMATCH"
            current.paymentStatus == OrderPaymentStatus.REFUND_FAILED &&
                current.paymentReconcileError in REFUND_REJECTION_ERRORS -> current.paymentReconcileError
            current.status == OrderStatus.PENDING_PAYMENT && trade?.status == TRADE_CLOSED &&
                (trade.hasPaymentEvidence || current.hasCollectionOrRefundEvidence()) -> CLOSED_PAID_REVIEW
            current.status == OrderStatus.PENDING_PAYMENT && trade?.status == TRADE_CLOSED &&
                current.alipayUnpaidCloseConfirmedAt == null -> CLOSED_REVIEW
            trade == null && current.paymentReconcileError in setOf(CLOSED_REVIEW, CLOSED_PAID_REVIEW) ->
                current.paymentReconcileError
            current.status == OrderStatus.PENDING_PAYMENT && trade == null && current.alipayTradeNo == null &&
                current.alipayClosedObservedAt == null && !current.hasCollectionOrRefundEvidence() &&
                current.alipayExpiresAt?.plusMinutes(NOT_FOUND_GRACE_MINUTES)?.isAfter(now()) == false -> NOT_FOUND_REVIEW
            trade == null -> "TRADE_NOT_EXIST"
            else -> current.paymentReconcileError
        }
        return AdminOrderPaymentView(
            orderNo = current.orderNo,
            orderStatus = current.status,
            paymentStatus = current.paymentStatus,
            provider = PaymentProviderId("alipay"),
            providerStatus = when (trade?.status?.takeIf { amountMatchesOrder == true }) {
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
            amountMatchesOrder = amountMatchesOrder,
            failureCode = failureCode,
            failureMessage = when (failureCode) {
                NOT_FOUND_REVIEW -> "请按商户订单号在支付宝商家平台核对交易及账单，再重新核验。"
                CLOSED_REVIEW -> "请在支付宝商家平台核对交易是否未付关闭，或已收款且全额退款。"
                CLOSED_PAID_REVIEW -> "支付宝交易已关闭且存在收款证据，请核对退款流水及金额后重新核验。"
                QUERY_UNVERIFIED -> "支付宝查单结果无法核验，请检查应用与商户配置后重试。"
                REFUND_REVIEW -> "请在支付宝商家平台核对已存在的退款单号和实退金额。"
                REFUND_UNVERIFIED -> "支付宝退款结果暂无法核验，请查询原退款单并核对账单。"
                REFUND_WINDOW_CLOSED -> "支付宝退款窗口已关闭，请查询原退款单并人工处理。"
                REFUND_NOT_ALLOWED -> "支付宝拒绝本次退款，请查询原退款单并核对拒绝原因。"
                else -> null
            },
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
        var trade = queryTrade(gateway, candidate)
        if (trade != null && !tradeMatches(candidate, trade)) {
            throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
        }
        if (trade?.status == WAIT_BUYER_PAY && !trade.hasPaymentEvidence && !candidate.hasCollectionOrRefundEvidence() &&
            candidate.alipayClosedObservedAt == null && candidate.alipayNoticePendingAt == null
        ) {
            val pendingTrade = trade
            val closed = try {
                gateway.close(candidate.orderNo, pendingTrade.tradeNo)
            } catch (_: AlipayGatewayException) {
                recordMetric("close_failed")
                false
            }
            if (closed) {
                applyUnpaidClose(candidate, pendingTrade)
                return orders.findStatusById(orderId) == OrderStatus.CANCELLED
            }
            trade = queryTrade(gateway, candidate)
        }
        observe(candidate, trade)
        return orders.findStatusById(orderId) == OrderStatus.CANCELLED
    }

    enum class UnpaidChannelResult { TRADE_NOT_EXIST, CLOSED_UNPAID }

    fun confirmExpiredUnpaid(adminId: Long, orderNo: String, channelResult: UnpaidChannelResult, reason: String): OrderEntity {
        val evidence = reason.trim()
        if (evidence.length !in 10..200) throw ParamErrorException("支付宝渠道核验记录须为 10 至 200 个字符")
        val candidate = requireNotNull(transactions.execute {
            val order = orders.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
            requireExpiredUncollected(order)
            order
        })
        if (channelResult == UnpaidChannelResult.TRADE_NOT_EXIST &&
            candidate.alipayExpiresAt?.plusMinutes(NOT_FOUND_GRACE_MINUTES)?.isAfter(now()) != false
        ) throw OrderStatusException("请在支付宝付款有效期结束满 5 分钟后重新核验")

        val trade = try {
            queryTrade(gateway(), candidate)
        } catch (_: AlipayGatewayException) {
            throw OrderStatusException("支付宝查单结果无法核验，请确认商户配置后重试")
        }
        if (trade != null && !tradeMatches(candidate, trade)) {
            throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
        }
        // 已核验的收款证据按系统对账记录，不使用管理员关单身份。
        if (trade?.status == TRADE_CLOSED && trade.hasPaymentEvidence) observe(candidate, trade)
        if (trade?.hasPaymentEvidence == true || trade?.status in PAID_STATES) {
            throw OrderStatusException("支付宝交易有收款记录，请核验收款或退款")
        }
        if (channelResult == UnpaidChannelResult.TRADE_NOT_EXIST &&
            (trade != null || candidate.alipayTradeNo != null || candidate.alipayClosedObservedAt != null)
        ) throw OrderStatusException("支付宝存在交易记录，请重新核对渠道状态")
        if (channelResult == UnpaidChannelResult.CLOSED_UNPAID && trade?.status != TRADE_CLOSED) {
            throw OrderStatusException("支付宝查单尚未确认交易已关闭，请重新核对渠道状态")
        }

        return requireNotNull(transactions.execute {
            adminAccess.requireAdminForUpdate(adminId)
            val order = orders.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
            if (order.paymentRevision != candidate.paymentRevision) {
                throw OrderStatusException("核验期间订单支付状态已变化，请刷新后重新核验")
            }
            requireExpiredUncollected(order)
            if (channelResult == UnpaidChannelResult.TRADE_NOT_EXIST &&
                (order.alipayTradeNo != null || order.alipayClosedObservedAt != null || order.alipayExpiresAt != candidate.alipayExpiresAt)
            ) throw OrderStatusException("核验期间支付宝交易状态已变化，请刷新后重新核验")
            if (trade != null) {
                if (!tradeMatches(order, trade)) throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
                order.alipayTradeNo = trade.tradeNo
                order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
            }
            applyCancelled(
                order,
                CHANNEL_VERIFIED_UNPAID,
                mapOf(
                    "adminId" to adminId,
                    "alipayChannelResult" to channelResult.name,
                    "alipayTradeNo" to trade?.tradeNo,
                    "alipayVerificationReason" to evidence,
                ),
            )
            order
        })
    }

    fun restoreFulfillmentAfterRefundRejection(adminId: Long, taskId: Long, reason: String): OutboxEvent {
        adminAccess.requireAdmin(adminId)
        val note = reason.trim()
        if (note.length !in 1..200) throw ParamErrorException("核查说明须为 1 至 200 个字符且不能全为空白")
        val task = outbox.findById(taskId).orElse(null) ?: throw ResourceNotFoundException("支付宝退款拒绝任务不存在")
        val rejection = PaymentTaskScope.alipayRejection(task)
            ?: throw ResourceNotFoundException("支付宝退款拒绝任务不存在")
        if (task.lastErrorCode == PaymentTaskScope.ALIPAY_REFUND_RESTORED &&
            task.lastReplayedBy == adminId && rejection.resolutionReason == note
        ) return task
        val candidate = orders.findById(task.aggregateId).orElseThrow { OrderNotFoundException() }
        requireRestorableFulfillment(candidate, task, rejection)
        val tradeNo = requireNotNull(candidate.alipayTradeNo)
        val gateway = gateway()
        if (gateway.queryRefund(candidate.orderNo, rejection.refundAttemptKey, tradeNo, requireExistingTrade = true) != null) {
            throw OrderStatusException("原支付宝退款仍有渠道记录，请继续核查")
        }
        val trade = gateway.query(candidate.orderNo)
        if (trade == null || !tradeMatches(candidate, trade) || trade.status !in PAID_STATES ||
            trade.receiptAmount?.compareTo(candidate.totalAmount) != 0 || trade.additionalStatus != null ||
            (trade.refundAmountReported?.signum() ?: 0) != 0
        ) throw OrderStatusException("支付宝未确认原实收金额、币种及可用资金，请继续核查")

        return requireNotNull(transactions.execute {
            adminAccess.requireAdminForUpdate(adminId)
            val order = orders.lockById(task.aggregateId) ?: throw OrderNotFoundException()
            val current = outbox.lockById(taskId) ?: throw ResourceNotFoundException("支付宝退款拒绝任务不存在")
            val currentRejection = PaymentTaskScope.alipayRejection(current)
            if (current.lastErrorCode == PaymentTaskScope.ALIPAY_REFUND_RESTORED &&
                current.lastReplayedBy == adminId && currentRejection?.resolutionReason == note
            ) return@execute current
            if (currentRejection != rejection || order.paymentRevision != candidate.paymentRevision ||
                !tradeMatches(order, trade)
            ) throw OrderStatusException("订单资金状态已变化，请刷新后重新核查")
            requireRestorableFulfillment(order, current, rejection)

            val actedAt = now()
            taskAudit.save(PaymentTaskReplayAudit(
                taskId = taskId, operatorId = adminId, reason = note,
                previousStatus = current.status, previousAttempts = current.attempts, replayedAt = actedAt,
            ))
            current.payload = messageMapper.writeValueAsString(mapOf(
                "refundAttemptKey" to rejection.refundAttemptKey, "channelCode" to rejection.channelCode,
                "errorCode" to rejection.errorCode, "resolutionReason" to note,
                "tradeNo" to trade.tradeNo, "receiptAmount" to trade.receiptAmount,
                "currency" to trade.currency, "tradeStatus" to trade.status,
            ))
            current.lastReplayedBy = adminId
            current.lastReplayedAt = actedAt
            current.status = OutboxEvent.Status.ACKNOWLEDGED
            current.acknowledgedAt = actedAt.toInstant(ZoneOffset.UTC)
            current.nextAttemptAt = null
            current.lastErrorCode = PaymentTaskScope.ALIPAY_REFUND_RESTORED
            order.paymentStatus = OrderPaymentStatus.PAID
            finish(order)
            current
        })
    }

    private fun requireRestorableFulfillment(
        order: OrderEntity, task: OutboxEvent, rejection: PaymentTaskScope.AlipayRejection,
    ) {
        requireMerchant(order)
        val id = requireNotNull(order.id)
        if (!PaymentTaskScope.isOpenAlipayRejection(task) ||
            order.paymentStatus != OrderPaymentStatus.REFUND_FAILED ||
            order.paymentReconcileError !in REFUND_REJECTION_ERRORS || order.paymentReconcileError != rejection.errorCode ||
            order.refundAttemptKey != rejection.refundAttemptKey ||
            order.status !in setOf(OrderStatus.PAID, OrderStatus.SHIPPED) || order.refundPreviousStatus != order.status ||
            order.refundPreviousPaymentStatus != OrderPaymentStatus.PAID || order.cancelledAt != null ||
            order.paidAt == null || order.refundRequestedAt == null || order.alipayTradeNo == null ||
            order.paymentCancellationPending || order.alipayCancellationRequestedAt != null ||
            order.alipayNoticePendingAt != null || order.alipayClosedObservedAt != null ||
            order.hasUnverifiedAlipayRefundEvidence() || order.refundedAmount.signum() != 0 ||
            order.refundedAt != null || order.refundInventoryApplied ||
            refundAssociations.findAllByOrderId(id).isNotEmpty() ||
            outbox.findRefundConfirmationPayloads(id).isNotEmpty() ||
            notices.existsByOrderNoAndDisposition(order.orderNo, "REFUND_UNKNOWN") ||
            orders.findIdsWithOpenInventoryReviews(listOf(id), PaymentInventoryReview.EVENT_TYPE).isNotEmpty()
        ) throw OrderStatusException("仅可恢复原已付款且库存仍保留、没有退款流水或其他冻结的履约订单")
    }

    fun reconcileRefund(orderId: Long, expectedAttemptKey: String? = null, submit: Boolean = true) {
        val candidate = orders.findById(orderId).orElse(null) ?: return
        if ((candidate.paymentStatus != OrderPaymentStatus.REFUNDING &&
                (submit || candidate.paymentStatus != OrderPaymentStatus.REFUND_FAILED)) ||
            (expectedAttemptKey != null && expectedAttemptKey != candidate.refundAttemptKey)
        ) return
        requireMerchant(candidate)
        val attempt = requireNotNull(candidate.refundAttemptKey)
        val tradeNo = requireNotNull(candidate.alipayTradeNo)
        if (confirmedRefunds(candidate).any { it.refund.providerRefundId == attempt }) {
            recordRefundReconcileError(candidate, REFUND_REVIEW)
            return
        }
        val expected = candidate.totalAmount - candidate.refundedAmount
        check(expected.signum() > 0)
        val gateway = gateway()
        var rejectionCode: String? = null
        val result = try {
            val before = gateway.queryRefund(candidate.orderNo, attempt, tradeNo)
            when {
                before != null || !submit -> before
                candidate.hasUnverifiedAlipayRefundEvidence() || candidate.alipayNoticePendingAt != null -> {
                    recordRefundReconcileError(candidate, REFUND_REVIEW)
                    null
                }
                else -> {
                    val canSubmit = transactions.execute {
                        val current = orders.lockById(orderId) ?: return@execute false
                        current.paymentStatus == OrderPaymentStatus.REFUNDING && current.refundAttemptKey == attempt &&
                            current.paymentRevision == candidate.paymentRevision &&
                            !current.hasUnverifiedAlipayRefundEvidence() && current.alipayNoticePendingAt == null
                    } == true
                    if (!canSubmit) return
                    if (candidate.status in CLOSED_ORDERS) recordMetric("compensation_requested")
                    try {
                        gateway.refund(candidate.orderNo, attempt, expected, tradeNo)
                    } catch (exception: AlipayRefundRejectedException) {
                        rejectionCode = exception.rejectionCode
                    }
                    gateway.queryRefund(candidate.orderNo, attempt, tradeNo)
                }
            }
        } catch (exception: AlipayGatewayException) {
            recordRefundReconcileError(candidate, REFUND_UNVERIFIED)
            throw exception
        }
        if (result is AlipayRefundQuery.Confirmed && result.amount.compareTo(expected) != 0) {
            recordRefundReconcileError(candidate, REFUND_REVIEW)
            throw OrderStatusException("支付宝退款金额与本次申请不匹配")
        }
        if (result !is AlipayRefundQuery.Confirmed && (result != null || rejectionCode == null)) {
            if (result == AlipayRefundQuery.Unconfirmed) recordRefundReconcileError(candidate, REFUND_UNVERIFIED)
            return
        }
        transactions.executeWithoutResult {
            val order = orders.lockById(orderId) ?: return@executeWithoutResult
            if (order.paymentStatus !in setOf(OrderPaymentStatus.REFUNDING, OrderPaymentStatus.REFUND_FAILED) ||
                order.refundAttemptKey != attempt ||
                order.alipayTradeNo != tradeNo || order.totalAmount.subtract(order.refundedAmount).compareTo(expected) != 0
            ) return@executeWithoutResult
            if (result is AlipayRefundQuery.Confirmed) {
                applyConfirmedRefund(order, attempt, tradeNo, expected)
            } else if (order.paymentStatus == OrderPaymentStatus.REFUNDING && order.paymentRevision == candidate.paymentRevision) {
                applyRefundRejection(order, requireNotNull(rejectionCode))
            }
        }
    }

    fun queryRefund(order: OrderEntity): OrderRefundStatusView {
        val orderId = requireNotNull(order.id)
        if (order.refundAttemptKey == null) throw OrderStatusException("当前订单没有可查询的支付宝退款")
        try {
            reconcileRefund(orderId, submit = false)
        } catch (exception: AlipayGatewayException) {
            if (order.paymentStatus != OrderPaymentStatus.REFUND_FAILED) throw exception
        }
        val current = orders.findById(orderId).orElseThrow()
        val restoredRejection = current.paymentStatus == OrderPaymentStatus.PAID &&
            outbox.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "ORDER", orderId, PaymentTaskScope.ALIPAY_REFUND_REJECTED,
            )?.let {
                it.lastErrorCode == PaymentTaskScope.ALIPAY_REFUND_RESTORED &&
                    PaymentTaskScope.alipayRejection(it)?.refundAttemptKey == current.refundAttemptKey
            } == true
        val refundStatus = when (current.paymentStatus) {
            OrderPaymentStatus.REFUNDED, OrderPaymentStatus.PARTIALLY_REFUNDED -> "SUCCEEDED"
            OrderPaymentStatus.REFUND_FAILED -> "FAILED"
            else -> if (restoredRejection) "FAILED" else "PENDING"
        }
        val amount = current.refundedAmount.takeIf { refundStatus == "SUCCEEDED" && it.signum() > 0 }
            ?.let { PaymentAmount(it, "CNY") }
        val details = confirmedRefunds(current).map {
            OrderRefundDetailView(null, "SUCCEEDED", it.refund.amount, it.refund.providerRefundId)
        }
        return OrderRefundStatusView(
            current.orderNo, current.status, current.paymentStatus, null, refundStatus, amount,
            amount?.value?.compareTo(current.totalAmount)?.let { it == 0 },
            current.refundedAmount, if (refundStatus == "PENDING") BigDecimal.ZERO else current.totalAmount - current.refundedAmount,
            details,
            current.refundAttemptKey, "alipay",
        )
    }

    private fun recordRefundReconcileError(candidate: OrderEntity, error: String) {
        transactions.executeWithoutResult {
            val order = orders.lockById(requireNotNull(candidate.id)) ?: return@executeWithoutResult
            if (order.paymentStatus == OrderPaymentStatus.REFUNDING && order.paymentRevision == candidate.paymentRevision &&
                order.refundAttemptKey == candidate.refundAttemptKey && order.paymentReconcileError != error
            ) finish(order, error)
        }
    }

    private fun applyRefundRejection(order: OrderEntity, channelCode: String) {
        if (order.status == OrderStatus.REFUNDING) {
            order.status = order.refundPreviousStatus ?: when {
                order.deliveredAt != null -> OrderStatus.DELIVERED
                order.shippedAt != null -> OrderStatus.SHIPPED
                else -> OrderStatus.PAID
            }
        }
        order.paymentStatus = OrderPaymentStatus.REFUND_FAILED
        val error = if (channelCode in setOf(TRADE_FINISHED, "ACQ.TRADE_HAS_FINISHED")) REFUND_WINDOW_CLOSED else REFUND_NOT_ALLOWED
        finish(order, error)
        outbox.save(
            OutboxEvent(
                aggregateType = "ORDER", aggregateId = requireNotNull(order.id),
                eventType = PaymentTaskScope.ALIPAY_REFUND_REJECTED, status = OutboxEvent.Status.NEEDS_REPLAY,
                lastErrorCode = error, payload = messageMapper.writeValueAsString(
                    mapOf("refundAttemptKey" to order.refundAttemptKey, "channelCode" to channelCode, "errorCode" to error),
                ),
            ),
        )
    }

    // 调用方已持有订单行锁；唯一约束在数据库层保证每个交易与退款编号只关联一次。
    private fun associateRefund(orderId: Long, tradeNo: String, refundNo: String) {
        if (!refundAssociations.existsByOrderIdAndTradeNoAndRefundNo(orderId, tradeNo, refundNo)) {
            refundAssociations.save(AlipayRefundAssociation(orderId = orderId, tradeNo = tradeNo, refundNo = refundNo, observedAt = now()))
        }
    }

    private fun confirmedRefunds(order: OrderEntity): List<PaymentRefundNotice> =
        outbox.findRefundConfirmationPayloads(requireNotNull(order.id)).mapNotNull { payload ->
            runCatching { PaymentRefundNoticeCodec.decodeForDelivery(payload, requireNotNull(order.id), "REFUND_CONFIRMED") }
                .getOrNull()?.takeIf {
                    it.paymentProvider != "stripe" && it.refund.amount.currency == "CNY" &&
                        (order.alipayTradeNo == null || it.refund.providerPaymentId == order.alipayTradeNo)
                }
        }.distinctBy { it.refund.providerRefundId }

    private fun applyConfirmedRefund(
        order: OrderEntity, attempt: String, tradeNo: String, amount: BigDecimal, capturedAt: LocalDateTime? = null,
    ) {
        val orderId = requireNotNull(order.id)
        associateRefund(orderId, tradeNo, attempt)
        if (order.paymentStatus == OrderPaymentStatus.REFUND_FAILED && order.refundAttemptKey == attempt) {
            val task = outbox.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "ORDER", orderId, PaymentTaskScope.ALIPAY_REFUND_REJECTED,
            )
            task?.id?.let(outbox::lockById)?.takeIf {
                PaymentTaskScope.isOpenAlipayRejection(it) &&
                    PaymentTaskScope.alipayRejection(it)?.refundAttemptKey == attempt
            }?.apply {
                status = OutboxEvent.Status.ACKNOWLEDGED
                acknowledgedAt = clock.instant()
                nextAttemptAt = null
                lastErrorCode = PaymentTaskScope.ALIPAY_REFUND_LATER_CONFIRMED
            }
        }
        val cancelled = order.status in CLOSED_ORDERS
        val fulfilledBeforeDeletion = order.status == OrderStatus.DELETED && order.deletedPreviousStatus in setOf(
            OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED,
        )
        val previouslyFullyRefunded = order.refundInventoryApplied || order.status == OrderStatus.REFUNDED ||
            order.deletedPreviousStatus == OrderStatus.REFUNDED || order.paymentStatus == OrderPaymentStatus.REFUNDED
        val applyRefundInventory = !previouslyFullyRefunded && (!cancelled || fulfilledBeforeDeletion)
        val wasCollected = fulfilledBeforeDeletion || (order.paidAt != null && order.refundPreviousStatus != OrderStatus.REFUNDED)
        order.alipayTradeNo = tradeNo
        val localAttempt = order.refundAttemptKey == attempt && order.refundRequestedAt != null
        val activeOtherAttempt = order.paymentStatus == OrderPaymentStatus.REFUNDING && order.refundAttemptKey != attempt
        val cumulative = order.refundedAmount + amount
        check(amount.signum() > 0 && cumulative <= order.totalAmount)
        val full = cumulative.compareTo(order.totalAmount) == 0
        if (full && order.status == OrderStatus.PENDING_PAYMENT && order.paidAt == null) {
            PaymentSettlementEvidence.recordReceipt(
                outbox, order, tradeNo, capturedAt?.toInstant(ZoneOffset.UTC), clock.instant(),
            )
        }
        if (!full && order.status == OrderStatus.PENDING_PAYMENT) {
            recordOrderCollection(order, clock.instant(), orders, items, inventory, events)
        }
        if (!activeOtherAttempt || full) order.refundAttemptKey = attempt
        order.refundedAmount = cumulative
        order.refundedAt = now()
        if (full) {
            if (order.status in setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
                order.refundPreviousStatus = order.status
            }
            order.paymentStatus = OrderPaymentStatus.REFUNDED
            order.paymentCancellationPending = false
            order.alipayCancellationRequestedAt = null
            order.alipayCancellationReason = null
            order.alipayNoticePendingAt = null
            if (!cancelled) order.status = OrderStatus.REFUNDED
            if (applyRefundInventory) order.refundInventoryApplied = true
        } else if (!activeOtherAttempt) {
            order.paymentStatus = OrderPaymentStatus.PARTIALLY_REFUNDED
            if (order.status == OrderStatus.REFUNDING) order.status = order.refundPreviousStatus ?: OrderStatus.PAID
        }
        finish(order)
        val notice = PaymentRefundNotice(
            orderId, attempt, PaymentRefund(attempt, tradeNo, PaymentAmount(amount, "CNY"), PaymentRefundStatus.SUCCEEDED),
            order.refundRequestedAt.takeIf { localAttempt }, order.refundedAt,
            order.refundReason.takeIf { localAttempt }, order.refundReasonDetail.takeIf { localAttempt },
            paymentProvider = "alipay",
        )
        events.publishInTx("ORDER", orderId, "REFUND_CONFIRMED", PaymentRefundNoticeCodec.encode(notice))
        if (full && applyRefundInventory) {
            inventory.applyFullRefund(order, wasCollected)
            events.publishInTx("ORDER", orderId, "REFUNDED", """{"orderId":$orderId}""")
        }
    }

    private fun queryTrade(gateway: AlipayGateway, candidate: OrderEntity): AlipayTrade? =
        try {
            gateway.query(candidate.orderNo)
        } catch (exception: AlipayGatewayException) {
            transactions.executeWithoutResult {
                val order = orders.lockById(requireNotNull(candidate.id)) ?: return@executeWithoutResult
                if (order.paymentRevision == candidate.paymentRevision) {
                    order.alipayNotFoundObservedAt = null
                    finish(order, QUERY_UNVERIFIED)
                }
            }
            throw exception
        }

    private fun applyUnpaidClose(candidate: OrderEntity, trade: AlipayTrade) {
        transactions.executeWithoutResult {
            val order = orders.lockById(requireNotNull(candidate.id)) ?: return@executeWithoutResult
            if (order.status != OrderStatus.PENDING_PAYMENT || order.paymentStatus !in UNCOLLECTED ||
                order.alipayCancellationRequestedAt != candidate.alipayCancellationRequestedAt ||
                order.alipayCancellationReason != candidate.alipayCancellationReason ||
                order.alipayStartedAt != candidate.alipayStartedAt || order.alipayExpiresAt != candidate.alipayExpiresAt ||
                order.hasCollectionOrRefundEvidence() || order.alipayNoticePendingAt != null ||
                !tradeMatches(order, trade)
            ) return@executeWithoutResult
            requireMerchant(order)
            order.alipayTradeNo = trade.tradeNo
            order.alipayUnpaidCloseConfirmedAt = now()
            order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
            order.alipayNotFoundObservedAt = null
            applyCancelled(order, order.alipayCancellationReason)
        }
    }

    private fun observe(candidate: OrderEntity, trade: AlipayTrade?): Boolean {
        val canQueryRefunds = trade != null && tradeMatches(candidate, trade) &&
            (trade.status == TRADE_CLOSED || trade.status in PAID_STATES) &&
            candidate.paymentStatus != OrderPaymentStatus.REFUNDED && (candidate.alipayRefundObservedAt != null || candidate.alipayObservedRefundNo != null)
        val observations = if (canQueryRefunds) {
            refundAssociations.findAllByOrderId(requireNotNull(candidate.id))
        } else emptyList()
        val refundNumbers = observations.filter { it.tradeNo == trade?.tradeNo }.map { it.refundNo }.toMutableSet()
        if (canQueryRefunds) candidate.alipayObservedRefundNo?.let { legacy ->
            if (observations.none { it.refundNo == legacy }) refundNumbers.add(legacy)
        }
        val history = if (canQueryRefunds) confirmedRefunds(candidate) else emptyList()
        val recorded = history.associateBy { it.refund.providerRefundId }
        val pending = refundNumbers - recorded.keys
        val verified = mutableMapOf<String, BigDecimal>()
        for (number in pending) {
            val result = try {
                gateway().queryRefund(candidate.orderNo, number, requireNotNull(trade).tradeNo)
            } catch (_: AlipayGatewayException) {
                continue
            }
            if (result is AlipayRefundQuery.Confirmed) verified[number] = result.amount
        }
        return transactions.execute {
            val order = orders.lockById(requireNotNull(candidate.id)) ?: return@execute false
            if (order.paymentRevision != candidate.paymentRevision) return@execute false
            if (trade != null && !tradeMatches(order, trade)) throw OrderStatusException("支付宝交易、金额或币种与订单不匹配")
            if (trade != null) order.alipayNotFoundObservedAt = null
            if (canQueryRefunds && refundNumbers.isNotEmpty()) {
                val matchedTrade = requireNotNull(trade)
                val knownAmount = recorded.values.sumOf { it.refund.amount.value }
                val amount = verified.values.fold(BigDecimal.ZERO, BigDecimal::add)
                val attributable = order.refundedAmount.compareTo(knownAmount) == 0
                val overpaid = order.refundedAmount + amount > order.totalAmount
                if (!attributable || overpaid || verified.values.any { it.signum() <= 0 }) {
                    finish(order, REFUND_REVIEW)
                    return@execute true
                }
                val unresolved = pending.any { it !in verified } ||
                    observations.any { it.tradeNo != matchedTrade.tradeNo } ||
                    notices.existsByOrderNoAndDisposition(order.orderNo, "REFUND_UNKNOWN")
                for ((number, value) in verified) {
                    applyConfirmedRefund(order, number, matchedTrade.tradeNo, value, matchedTrade.paidAt)
                }
                if (order.paymentStatus != OrderPaymentStatus.REFUNDED && unresolved) {
                    order.alipayNoticePendingAt = order.alipayNoticePendingAt ?: now()
                    finish(order, REFUND_REVIEW)
                } else {
                    order.alipayObservedRefundNo = null
                    order.alipayRefundObservedAt = null
                    order.alipayNoticePendingAt = null
                    finish(order)
                }
                return@execute true
            }
            when (trade?.status) {
                in PAID_STATES -> {
                    if (order.alipayRefundObservedAt != null && order.paymentStatus != OrderPaymentStatus.REFUNDED) {
                        finish(order, REFUND_REVIEW)
                    } else {
                        order.alipayNoticePendingAt = null
                        val paidTrade = requireNotNull(trade)
                        applyCollected(order, paidTrade.tradeNo, paidTrade.status, paidTrade.paidAt)
                    }
                }
                TRADE_CLOSED -> {
                    val closedTrade = requireNotNull(trade)
                    val recordedClose = order.alipayUnpaidCloseConfirmedAt != null && order.alipayTradeNo == closedTrade.tradeNo
                    order.alipayTradeNo = closedTrade.tradeNo
                    order.alipayClosedObservedAt = order.alipayClosedObservedAt ?: now()
                    val paid = closedTrade.hasPaymentEvidence || order.hasCollectionOrRefundEvidence()
                    if (paid) order.alipayRefundObservedAt = order.alipayRefundObservedAt ?: now()
                    val unpaid = recordedClose && !paid
                    if (unpaid && order.status == OrderStatus.PENDING_PAYMENT && order.paymentStatus in UNCOLLECTED &&
                        order.alipayCancellationRequestedAt != null
                    ) {
                        applyCancelled(order, order.alipayCancellationReason)
                        return@execute true
                    }
                    if (order.alipayRefundObservedAt == null && !order.watchingLatePayment()) {
                        order.alipayNoticePendingAt = null
                    }
                    val error = when {
                        order.paymentStatus == OrderPaymentStatus.REFUNDED -> null
                        paid -> CLOSED_PAID_REVIEW
                        order.paymentStatus == OrderPaymentStatus.CANCELLED &&
                            (unpaid || order.cancelReason == CHANNEL_VERIFIED_UNPAID) -> null
                        else -> CLOSED_REVIEW
                    }
                    finish(order, error)
                }
                WAIT_BUYER_PAY -> {
                    order.alipayTradeNo = requireNotNull(trade).tradeNo
                    finish(order, order.paymentReconcileError)
                }
                null -> {
                    val observedAt = now()
                    val pastGrace = order.alipayExpiresAt?.plusMinutes(NOT_FOUND_GRACE_MINUTES)
                        ?.isBefore(observedAt) == true
                    val noTradeEvidence = order.alipayTradeNo == null && order.alipayClosedObservedAt == null &&
                        order.alipayNoticePendingAt == null && !order.hasCollectionOrRefundEvidence()
                    val repeated = order.alipayNotFoundObservedAt?.plusSeconds(properties.reconcileIntervalSeconds)
                        ?.isBefore(observedAt) == true
                    if (pastGrace && noTradeEvidence) order.alipayNotFoundObservedAt = order.alipayNotFoundObservedAt ?: observedAt
                    if (properties.gatewayExpiryVerified && pastGrace && noTradeEvidence && repeated &&
                        order.status == OrderStatus.PENDING_PAYMENT && order.paymentStatus in UNCOLLECTED &&
                        order.alipayCancellationRequestedAt != null
                    ) {
                        applyCancelled(order, order.alipayCancellationReason)
                        return@execute true
                    }
                    finish(order, when {
                        order.paymentReconcileError in setOf(CLOSED_REVIEW, CLOSED_PAID_REVIEW) -> order.paymentReconcileError
                        order.status == OrderStatus.PENDING_PAYMENT && pastGrace -> NOT_FOUND_REVIEW
                        else -> order.paymentReconcileError
                    })
                }
                else -> throw OrderStatusException("未识别的支付宝交易状态")
            }
            true
        } == true
    }

    private fun applyCollected(order: OrderEntity, tradeNo: String, tradeStatus: String, capturedAt: LocalDateTime?) {
        val paidAt = capturedAt?.toInstant(ZoneOffset.UTC)
        if (paidAt != null && PaymentSettlementEvidence.hasUndatedReceipt(outbox, requireNotNull(order.id))) {
            PaymentSettlementEvidence.recordReceipt(outbox, order, tradeNo, paidAt, clock.instant())
        }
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
        if (order.paidAt == null) {
            PaymentSettlementEvidence.recordReceipt(outbox, order, tradeNo, paidAt, clock.instant())
        }
        order.paidAt = order.paidAt ?: clock.instant()
        order.refundPreviousStatus = order.status
        order.refundPreviousPaymentStatus = order.paymentStatus
        val refundNo = order.refundAttemptKey ?: "${order.orderNo}-cancel"
        order.refundAttemptKey = refundNo
        order.refundRequestedAt = now()
        order.paymentCancellationPending = true
        if (tradeStatus == TRADE_FINISHED) {
            applyRefundRejection(order, tradeStatus)
        } else {
            order.paymentStatus = OrderPaymentStatus.REFUNDING
            val orderId = requireNotNull(order.id)
            events.publishInTx("ORDER", orderId, "PAYMENT_CONFLICT_REFUND", """{"orderId":$orderId,"refundAttemptKey":"$refundNo"}""")
        }
    }

    private fun applyCancelled(order: OrderEntity, reason: String?, operatorEvidence: Map<String, Any?> = emptyMap()) {
        val orderId = requireNotNull(order.id)
        order.status = OrderStatus.CANCELLED
        order.paymentStatus = OrderPaymentStatus.CANCELLED
        order.cancelledAt = clock.instant()
        order.cancelReason = reason
        order.paymentCancellationPending = false
        order.alipayCancellationRequestedAt = null
        order.alipayCancellationReason = null
        order.alipayNoticePendingAt = if (operatorEvidence.isNotEmpty()) {
            LocalDateTime.ofInstant(requireNotNull(order.cancelledAt), ZoneOffset.UTC).also { order.alipayNextReconcileAt = it }
        } else null
        finish(order)
        items.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach {
            inventory.account(order, it, PaymentInventoryOperation.RESTOCK)
        }
        if (reason == TIMEOUT || operatorEvidence.isNotEmpty()) {
            events.publishInTx("ORDER", orderId, "TIMEOUT", """{"orderId":$orderId}""")
        }
        events.publishInTx(
            "ORDER", orderId, "CANCELLED", messageMapper.writeValueAsString(mapOf("orderId" to orderId) + operatorEvidence),
        )
    }

    private fun finish(order: OrderEntity, error: String? = null) {
        order.paymentRevision += 1
        order.paymentReconciledAt = LocalDateTime.now(clock)
        if (order.paymentStatus != OrderPaymentStatus.REFUND_FAILED ||
            order.paymentReconcileError !in REFUND_REJECTION_ERRORS || error in REFUND_REJECTION_ERRORS
        ) order.paymentReconcileError = error
        orders.saveAndFlush(order)
    }

    private fun requireMerchant(order: OrderEntity) {
        if (order.effectivePaymentProvider != "alipay" || order.currency != "CNY" ||
            order.alipayAppId != properties.appId || order.alipaySellerId != properties.sellerId
        ) throw OrderStatusException("支付宝应用或收款商户与订单不匹配")
    }

    private fun requireExpiredUncollected(order: OrderEntity) {
        requireMerchant(order)
        if (order.alipayStartedAt == null || order.status != OrderStatus.PENDING_PAYMENT ||
            order.paymentStatus !in UNCOLLECTED || order.expiresAt?.isAfter(clock.instant()) != false ||
            order.alipayExpiresAt?.isAfter(now()) != false
        ) throw OrderStatusException("仅可收尾已过期且待支付的支付宝订单")
        if (order.hasCollectionOrRefundEvidence() || order.alipayNoticePendingAt != null) {
            throw OrderStatusException("订单存在待核验的通知或收款、退款记录，请先核验支付结果")
        }
    }

    private fun OrderEntity.hasCollectionOrRefundEvidence(): Boolean =
        paidAt != null || alipayRefundObservedAt != null || refundRequestedAt != null || refundAttemptKey != null ||
            refundedAt != null || refundedAmount.signum() > 0

    private fun OrderEntity.watchingLatePayment(): Boolean =
        paymentStatus == OrderPaymentStatus.CANCELLED && cancelReason == CHANNEL_VERIFIED_UNPAID &&
            cancelledAt?.plus(LATE_PAYMENT_WATCH)?.isAfter(clock.instant()) == true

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
        const val NOT_FOUND_REVIEW = "ALIPAY_NOT_FOUND_REVIEW"
        const val CLOSED_REVIEW = "ALIPAY_CLOSED_REVIEW"
        const val CLOSED_PAID_REVIEW = "ALIPAY_CLOSED_PAID_REVIEW"
        const val QUERY_UNVERIFIED = "ALIPAY_QUERY_UNVERIFIED"
        const val REFUND_UNVERIFIED = "ALIPAY_REFUND_UNVERIFIED"
        const val REFUND_REVIEW = "ALIPAY_REFUND_REVIEW"
        val REFUND_REJECTION_ERRORS = setOf(REFUND_WINDOW_CLOSED, REFUND_NOT_ALLOWED)
        const val CHANNEL_VERIFIED_UNPAID = "ALIPAY_CHANNEL_VERIFIED_UNPAID"
        const val LATE_PAYMENT_POLL_SECONDS = 300L
        val LATE_PAYMENT_WATCH: Duration = Duration.ofDays(7)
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
        val PAYMENT_AMOUNT_FIELDS = setOf("receipt_amount", "buyer_pay_amount", "point_amount")
        val CURRENCY_FIELDS = setOf("currency", "trans_currency", "pay_currency", "settle_currency", "refund_currency")
    }
}

private const val REFUND_WINDOW_CLOSED = "ALIPAY_REFUND_WINDOW_CLOSED"
private const val REFUND_NOT_ALLOWED = "ALIPAY_REFUND_NOT_ALLOWED"

internal fun OrderEntity.alipayRefundWindowClosed(): Boolean = paymentReconcileError == REFUND_WINDOW_CLOSED

internal fun OrderEntity.alipayRefundWasRejected(): Boolean =
    alipayRefundWindowClosed() || paymentReconcileError == REFUND_NOT_ALLOWED

internal fun OrderEntity.hasUnverifiedAlipayRefundEvidence(): Boolean =
    effectivePaymentProvider == "alipay" && paymentStatus != OrderPaymentStatus.REFUNDED &&
        refundedAmount < totalAmount &&
        (alipayRefundObservedAt != null || alipayObservedRefundNo != null ||
            (alipayClosedObservedAt != null && alipayUnpaidCloseConfirmedAt == null))

internal fun OrderEntity.hasAlipayShipmentFundingHold(): Boolean =
    effectivePaymentProvider == "alipay" &&
        (hasUnverifiedAlipayRefundEvidence() || alipayNoticePendingAt != null ||
            paymentStatus in setOf(
                OrderPaymentStatus.REFUNDING, OrderPaymentStatus.PARTIALLY_REFUNDED,
                OrderPaymentStatus.REFUNDED, OrderPaymentStatus.REFUND_FAILED,
            ))
