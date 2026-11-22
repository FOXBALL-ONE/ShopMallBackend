package top.foxball.shopmall.service

import com.stripe.model.Event
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentStatus
import java.math.BigDecimal

enum class AdminOrderPaymentQuerySource {
    PAYMENT_INTENT,
    CHECKOUT_SESSION,
    ALIPAY_TRADE,
}

data class AdminOrderPaymentView(
    val orderNo: String,
    val orderStatus: OrderStatus,
    val paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PENDING_PAYMENT,
    val provider: PaymentProviderId,
    val providerStatus: PaymentStatus,
    val querySource: AdminOrderPaymentQuerySource,
    val paymentIntentId: String?,
    val checkoutSessionId: String?,
    val paymentIntentStatus: String?,
    val checkoutSessionStatus: String?,
    val checkoutPaymentStatus: String?,
    val amount: PaymentAmount?,
    val amountMatchesOrder: Boolean?,
    val failureCode: String?,
    val failureMessage: String?,
    val providerTradeNo: String? = null,
    val merchantTradeNo: String? = null,
    val rawStatus: String? = null,
)

data class OrderRefundStatusView(
    val orderNo: String,
    val orderStatus: OrderStatus,
    val paymentStatus: OrderPaymentStatus,
    val stripeRefundId: String?,
    val providerRefundStatus: String?,
    val refundAmount: PaymentAmount?,
    val amountMatchesOrder: Boolean?,
    val refundedAmount: BigDecimal = BigDecimal.ZERO,
    val remainingRefundableAmount: BigDecimal = BigDecimal.ZERO,
    val refunds: List<OrderRefundDetailView> = emptyList(),
    val providerRefundId: String? = null,
    val paymentProvider: String = "stripe",
)

data class OrderRefundDetailView(
    val stripeRefundId: String?,
    val providerRefundStatus: String,
    val refundAmount: PaymentAmount,
    val providerRefundId: String? = null,
)

/**
 * Stripe Checkout 的订单侧适配服务。
 *
 * 负责消费已验签的 Stripe 支付和退款回调，并将远端支付操作交给外盒消费者可靠执行。
 */
interface OrderPaymentService {
    /**
     * 幂等处理 Stripe Checkout 回调；仅接受当前订单流程支持的事件类型。
     * 未关联订单或无法反序列化的有效回调会抛出异常，以便由上层记录并重试。
     */
    fun handleWebhookEvent(event: Event)

    /** 消费已持久化的回调，网络查询发生在本地事务之外。 */
    fun processWebhookEvent(eventId: String)

    fun reconcilePayment(orderId: Long)

    fun cancelAlipayUnpaid(orderId: Long, reason: String?, timeout: Boolean = false): Boolean

    fun reconcileAdminPayment(adminId: Long, orderNo: String): AdminOrderPaymentView

    /** 由管理员手动向 Stripe 查询订单的最新收款状态；此操作不修改本地订单状态。 */
    fun queryAdminPaymentStatus(adminId: Long, orderNo: String): AdminOrderPaymentView

    /** 管理端主动查询退款状态；Stripe 已确认成功时同步本地状态。 */
    fun queryAdminRefundStatus(adminId: Long, orderNo: String): OrderRefundStatusView

    /** 客户主动查询退款状态；Stripe 已确认成功时同步本地状态。 */
    fun queryCustomerRefundStatus(customerId: Long, orderNo: String): OrderRefundStatusView

    /** 在申请退款的事务内写入 Stripe 退款外盒事件。 */
    fun requestRefund(order: OrderEntity)

    /** 按外盒记录的退款尝试发起退款；历史任务和定期对账可省略尝试标识。 */
    fun reconcileRequestedRefund(orderId: Long, expectedAttemptKey: String? = null)

    /** 在当前事务内写入支付补偿外盒事件。 */
    fun cancelOrRefund(order: OrderEntity, reasonKey: String)

    /** 由外盒消费者执行 Checkout 会话失效及必要的退款补偿。 */
    fun reconcileCancellation(orderId: Long)

    /** 处理本地已取消但 Stripe 已支付的冲突退款；重放任务时校验其退款尝试。 */
    fun reconcileConflictRefund(orderId: Long, expectedAttemptKey: String? = null)
}
