package top.foxball.shopmall.entity.jdbc

/**
 * 订单本地付款生命周期。它与 [OrderStatus] 的履约生命周期独立，避免退款期间将
 * "已经收款"误判为订单已经作废。
 */
enum class OrderPaymentStatus {
    PENDING_PAYMENT,
    /** 已提交付款，等待支付渠道确认。 */
    PROCESSING,
    PAID,
    REFUNDING,
    /** 已取消订单的退款补偿失败，保留资金处理入口。 */
    REFUND_FAILED,
    PARTIALLY_REFUNDED,
    REFUNDED,
    CANCELLED,
}
