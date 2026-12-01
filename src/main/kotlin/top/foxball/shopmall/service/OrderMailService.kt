package top.foxball.shopmall.service

/** 订单付款及退款的客户通知邮件服务。 */
interface OrderMailService {
    /** 根据订单聚合数据向客户发送付款成功确认邮件；Stripe 未提供托管收据时不展示收据入口。 */
    fun sendPaymentConfirmation(orderId: Long, stripeReceiptUrl: String?) =
        preparePaymentConfirmation(orderId, stripeReceiptUrl, null).invoke()

    fun preparePaymentConfirmation(orderId: Long, stripeReceiptUrl: String?, attemptId: String?): () -> Unit

    /** Stripe 已接受退款请求后，向客户发送包含订单及退款信息的通知。 */
    fun sendRefundRequested(notice: PaymentRefundNotice) = prepareRefundRequested(notice, null).invoke()

    fun prepareRefundRequested(notice: PaymentRefundNotice, attemptId: String?): () -> Unit

    /** 仅在快照中的退款状态为成功时，向客户发送该笔退款的确认通知。 */
    fun sendRefundConfirmation(notice: PaymentRefundNotice) = prepareRefundConfirmation(notice, null).invoke()

    fun prepareRefundConfirmation(notice: PaymentRefundNotice, attemptId: String?): () -> Unit
}
