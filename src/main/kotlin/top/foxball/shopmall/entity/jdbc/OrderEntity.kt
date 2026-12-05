package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.Column
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime

/**
 * 商城订单聚合根，对应一次从待支付到完成或取消的交易流程。
 *
 * 订单保存下单时的金额和收货地址快照，以及支付、取消、发货和签收等关键时间点；订单明细
 * 由 [OrderItem] 持有外键，避免在聚合根中维护可能被延迟加载的明细集合。
 */
@Entity
@Table(
    name = "orders",
    indexes = [
        Index(name = "idx_orders_no", columnList = "order_no"),
        Index(name = "idx_orders_customer_status", columnList = "customer_id,status"),
        Index(name = "idx_orders_customer_created", columnList = "customer_id,created_at"),
        Index(name = "idx_orders_status_timeout", columnList = "status,expires_at"),
    ],
)
class OrderEntity(
    /** 订单的数据库自增主键。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    /** 面向商户和客户展示的唯一订单号。 */
    @field:Size(max = 32)
    @Column(name = "order_no", nullable = false, unique = true, length = 32)
    var orderNo: String = "",

    /** 下单客户的用户标识。 */
    @field:Min(1)
    @Column(name = "customer_id", nullable = false)
    var customerId: Long = 0,

    /** 订单当前所处的业务生命周期状态。 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    var status: OrderStatus = OrderStatus.PENDING_PAYMENT,

    /** 订单在支付渠道侧的本地收款/退款状态，与履约状态独立维护。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", nullable = false, length = 24)
    var paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PENDING_PAYMENT,

    /** 商品明细的成交金额小计，未包含运费、税费和优惠。 */
    @field:Digits(integer = 10, fraction = 2)
    @Column(name = "items_subtotal", nullable = false, precision = 12, scale = 2)
    var itemsSubtotal: BigDecimal = BigDecimal.ZERO,

    /** 本订单向客户收取的运费。 */
    @field:Digits(integer = 10, fraction = 2)
    @Column(name = "shipping_fee", nullable = false, precision = 12, scale = 2)
    var shippingFee: BigDecimal = BigDecimal.ZERO,

    /** 本订单向客户收取的税费。 */
    @field:Digits(integer = 10, fraction = 2)
    @Column(name = "tax_amount", nullable = false, precision = 12, scale = 2)
    var taxAmount: BigDecimal = BigDecimal.ZERO,

    /** 本订单抵扣的优惠金额。 */
    @field:Digits(integer = 10, fraction = 2)
    @Column(name = "discount_amount", nullable = false, precision = 12, scale = 2)
    var discountAmount: BigDecimal = BigDecimal.ZERO,

    /** 最终应付总额，包含商品、运费和税费并扣除优惠。 */
    @field:Digits(integer = 10, fraction = 2)
    @Column(name = "total_amount", nullable = false, precision = 12, scale = 2)
    var totalAmount: BigDecimal = BigDecimal.ZERO,

    /** 订单结算币种，使用大写 ISO 4217 代码。 */
    @field:Pattern(regexp = "^[A-Z]{3}$")
    @Column(nullable = false, length = 3)
    var currency: String = "USD",

    /** 支付提供商侧的支付意图标识，用于查询、回调和取消支付。 */
    @Column(name = "payment_intent_id", unique = true, length = 255)
    var paymentIntentId: String? = null,

    /** Stripe Checkout 托管支付会话标识，用于回调关联和使未完成会话失效。 */
    @Column(name = "stripe_checkout_session_id", unique = true, length = 255)
    var stripeCheckoutSessionId: String? = null,

    /** Stripe 退款标识，用于主动查询和回调关联。 */
    @Column(name = "stripe_refund_id", unique = true, length = 255)
    var stripeRefundId: String? = null,

    /** 每次退款申请的稳定标识，同时写入 Stripe metadata 与幂等键。 */
    @Column(name = "refund_attempt_key", length = 128)
    var refundAttemptKey: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "refund_previous_status", length = 24)
    var refundPreviousStatus: OrderStatus? = null,

    /** 区分履约结束后的隐藏订单与取消后的隐藏订单，避免迟到付款误触发退款。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "deleted_previous_status", length = 24)
    var deletedPreviousStatus: OrderStatus? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "refund_previous_payment_status", length = 24)
    var refundPreviousPaymentStatus: OrderPaymentStatus? = null,

    /** 已确认成功的累计退款金额，避免多笔部分退款被当作互不相关的退款。 */
    @Column(name = "refunded_amount", nullable = false, precision = 12, scale = 2)
    var refundedAmount: BigDecimal = BigDecimal.ZERO,

    /** 全额退款的库存与销量已处理；支付冲正或软删除不应让这一步重复执行。 */
    @Column(name = "refund_inventory_applied", nullable = false, columnDefinition = "boolean default false")
    var refundInventoryApplied: Boolean = false,

    /** 取消后远端付款尚未终结或退款补偿尚未完成时，不允许删除订单。 */
    @Column(name = "payment_cancellation_pending", nullable = false)
    var paymentCancellationPending: Boolean = false,

    /** 渠道查询快照的并发版本；短事务只应用仍匹配的查询结果。 */
    @Column(name = "payment_revision", nullable = false)
    var paymentRevision: Long = 0,

    @Column(name = "payment_reconciled_at")
    var paymentReconciledAt: LocalDateTime? = null,

    @Column(name = "payment_reconcile_error", length = 128)
    var paymentReconcileError: String? = null,

    /** 下单时固化的收货地址快照。 */
    @field:Valid
    @Embedded
    var shippingAddress: OrderShippingAddress = OrderShippingAddress(),

    /** 客户在下单时填写的可选备注。 */
    @field:Size(max = 500)
    @Column(name = "client_message", length = 500)
    var clientMessage: String? = null,

    /** 待支付订单的支付截止时间。 */
    @Column(name = "expires_at")
    var expiresAt: Instant? = null,

    /** 支付成功并完成本地状态推进的时间。 */
    @Column(name = "paid_at")
    var paidAt: Instant? = null,

    /** 向支付渠道提交退款请求的本地时间。 */
    @Column(name = "refund_requested_at")
    var refundRequestedAt: LocalDateTime? = null,

    /** 退款申请时选择的标准化原因，可由客户或管理员填写；仅退款流程使用。 */
    @field:Size(max = 64)
    @Column(name = "refund_reason", length = 64)
    var refundReason: String? = null,

    /** 退款申请时补充的自由文本说明；仅退款流程使用。 */
    @field:Size(max = 200)
    @Column(name = "refund_reason_detail", length = 200)
    var refundReasonDetail: String? = null,

    /** Stripe 确认退款成功的本地时间。 */
    @Column(name = "refunded_at")
    var refundedAt: LocalDateTime? = null,

    /** 订单取消生效的时间。 */
    @Column(name = "cancelled_at")
    var cancelledAt: Instant? = null,

    /** 首次发货的时间。 */
    @Column(name = "shipped_at")
    var shippedAt: Instant? = null,

    /** 确认签收或配送完成的时间。 */
    @Column(name = "delivered_at")
    var deliveredAt: Instant? = null,

    /** 取消订单时记录的原因。 */
    @field:Size(max = 200)
    @Column(name = "cancel_reason", length = 200)
    var cancelReason: String? = null,

    /** 订单创建时间，由 Hibernate 自动写入。 */
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant? = null,

    /** 订单最后更新时间，由 Hibernate 自动刷新。 */
    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant? = null,

    @Column(name = "payment_provider", length = 32)
    var paymentProvider: String? = null,

    @Column(name = "checkout_fx_rate", precision = 20, scale = 8)
    var checkoutFxRate: BigDecimal? = null,

    @Column(name = "alipay_trade_no", length = 64, unique = true)
    var alipayTradeNo: String? = null,

    @Column(name = "alipay_app_id", length = 32)
    var alipayAppId: String? = null,

    @Column(name = "alipay_seller_id", length = 30)
    var alipaySellerId: String? = null,

    @Column(name = "alipay_started_at")
    var alipayStartedAt: LocalDateTime? = null,

    @Column(name = "alipay_expires_at")
    var alipayExpiresAt: LocalDateTime? = null,

    @Column(name = "alipay_cancellation_requested_at")
    var alipayCancellationRequestedAt: LocalDateTime? = null,

    @Column(name = "alipay_cancellation_reason", length = 200)
    var alipayCancellationReason: String? = null,

    @Column(name = "alipay_unpaid_close_confirmed_at")
    var alipayUnpaidCloseConfirmedAt: LocalDateTime? = null,

    @Column(name = "alipay_closed_observed_at")
    var alipayClosedObservedAt: LocalDateTime? = null,

    @Column(name = "alipay_next_reconcile_at")
    var alipayNextReconcileAt: LocalDateTime? = null,

    @Column(name = "alipay_not_found_observed_at")
    var alipayNotFoundObservedAt: LocalDateTime? = null,

    @Column(name = "alipay_notice_pending_at")
    var alipayNoticePendingAt: LocalDateTime? = null,

    @Column(name = "alipay_refund_observed_at")
    var alipayRefundObservedAt: LocalDateTime? = null,

    @Column(name = "alipay_observed_refund_no", length = 64)
    var alipayObservedRefundNo: String? = null,

    @Column(name = "alipay_reconcile_attempts", nullable = false)
    var alipayReconcileAttempts: Int = 0,
)

val OrderEntity.effectivePaymentProvider: String
    get() = paymentProvider ?: "stripe"

val OrderEntity.customerFacingStatus: OrderStatus
    get() = when {
        status != OrderStatus.DELETED -> status
        deletedPreviousStatus in customerFulfillmentHistory -> requireNotNull(deletedPreviousStatus)
        deletedPreviousStatus == OrderStatus.REFUNDED && refundPreviousStatus == OrderStatus.COMPLETED -> OrderStatus.COMPLETED
        deletedPreviousStatus == OrderStatus.REFUNDED &&
            (refundPreviousStatus == OrderStatus.DELIVERED || deliveredAt != null) -> OrderStatus.REFUNDED
        else -> OrderStatus.DELETED
    }

private val customerFulfillmentHistory = setOf(OrderStatus.COMPLETED, OrderStatus.DELIVERED)

fun OrderEntity.hasRefundHistory(): Boolean =
    refundRequestedAt != null || refundAttemptKey != null || stripeRefundId != null ||
        refundedAt != null || refundedAmount.signum() > 0 || paymentStatus in setOf(
            OrderPaymentStatus.REFUNDING,
            OrderPaymentStatus.REFUND_FAILED,
            OrderPaymentStatus.PARTIALLY_REFUNDED,
            OrderPaymentStatus.REFUNDED,
        )
