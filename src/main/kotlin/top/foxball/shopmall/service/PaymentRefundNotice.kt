package top.foxball.shopmall.service

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 退款事件发生时的不可变通知快照；重试时不得用订单上的当前退款覆盖。 */
data class PaymentRefundNotice(
    val orderId: Long,
    val refundAttemptKey: String?,
    val refund: PaymentRefund,
    val requestedAt: LocalDateTime?,
    val confirmedAt: LocalDateTime?,
    val reason: String?,
    val reasonDetail: String?,
    val paymentProvider: String? = null,
)

object PaymentRefundNoticeCodec {
    private val mapper = JsonMapper()
    const val UNRECOVERABLE_ERROR_CODE = "REFUND_NOTICE_SNAPSHOT_UNRECOVERABLE"
    const val HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE = "REFUND_NOTICE_HISTORICAL_DELIVERY_UNVERIFIED"

    fun encode(notice: PaymentRefundNotice): String = mapper.writeValueAsString(
        mapOf(
            "orderId" to notice.orderId,
            "refundAttemptKey" to notice.refundAttemptKey,
            "paymentProvider" to notice.paymentProvider,
            "refund" to mapOf(
                "providerRefundId" to notice.refund.providerRefundId,
                "providerPaymentId" to notice.refund.providerPaymentId,
                "amount" to mapOf(
                    "value" to notice.refund.amount.value.toPlainString(),
                    "currency" to notice.refund.amount.currency,
                ),
                "status" to notice.refund.status.name,
                "rawStatus" to notice.refund.rawStatus,
            ),
            "requestedAt" to notice.requestedAt?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            "confirmedAt" to notice.confirmedAt?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            "reason" to notice.reason,
            "reasonDetail" to notice.reasonDetail,
        ),
    )

    fun decode(payload: String): PaymentRefundNotice {
        val root = mapper.readTree(payload)
        require(root.isObject) { "Refund notice must be a JSON object" }
        val orderId = requireNotNull(root.get("orderId")) { "Refund notice orderId is required" }
        require(orderId.isIntegralNumber && orderId.canConvertToLong() && orderId.asLong() > 0) {
            "Refund notice orderId must be a positive integer"
        }
        val refund = requireNotNull(root.get("refund")) { "Refund notice snapshot is required" }
        require(refund.isObject) { "Refund notice snapshot must be an object" }
        val amount = requireNotNull(refund.get("amount")) { "Refund notice amount is required" }
        require(amount.isObject) { "Refund notice amount must be an object" }
        return PaymentRefundNotice(
            orderId = orderId.asLong(),
            refundAttemptKey = optionalText(root, "refundAttemptKey"),
            refund = PaymentRefund(
                providerRefundId = requiredText(refund, "providerRefundId"),
                providerPaymentId = requiredText(refund, "providerPaymentId"),
                amount = PaymentAmount(
                    requiredText(amount, "value").toBigDecimal(),
                    requiredText(amount, "currency"),
                ),
                status = PaymentRefundStatus.valueOf(requiredText(refund, "status")),
                rawStatus = optionalText(refund, "rawStatus"),
            ),
            requestedAt = optionalText(root, "requestedAt")?.let {
                LocalDateTime.parse(it, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            },
            confirmedAt = optionalText(root, "confirmedAt")?.let {
                LocalDateTime.parse(it, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            },
            reason = optionalText(root, "reason"),
            reasonDetail = optionalText(root, "reasonDetail"),
            paymentProvider = optionalText(root, "paymentProvider"),
        )
    }

    fun decodeForDelivery(payload: String, orderId: Long, eventType: String): PaymentRefundNotice = try {
        decode(payload).also { notice ->
            require(notice.orderId == orderId) { "Refund notice orderId does not match the outbox aggregate" }
            require(notice.refund.providerRefundId.isNotBlank() && notice.refund.providerPaymentId.isNotBlank())
            require(notice.paymentProvider == null || notice.paymentProvider == "stripe" || notice.paymentProvider == "alipay") {
                "Refund notice has an unsupported payment provider"
            }
            require(eventType != "REFUND_CONFIRMED" || notice.refund.status == PaymentRefundStatus.SUCCEEDED) {
                "Refund confirmation requires a succeeded refund"
            }
        }
    } catch (ex: Exception) {
        throw InvalidRefundNoticeSnapshotException(ex)
    }

    fun replayBlockReason(event: OutboxEvent): String? {
        if (event.aggregateType != "ORDER" || event.eventType !in setOf("REFUND_REQUESTED_NOTICE", "REFUND_CONFIRMED")) {
            return null
        }
        val reason = if (event.lastErrorCode == HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE) {
            "历史退款通知的投递结果未知，已暂停自动重试。"
        } else {
            try {
                decodeForDelivery(event.payload, event.aggregateId, event.eventType)
                return null
            } catch (_: InvalidRefundNoticeSnapshotException) {
                "退款通知缺少可核验的退款快照，无法重试。"
            }
        }
        return "$reason 请核对支付渠道的退款编号、金额、状态及邮件投递记录，再登记处理结论。"
    }

    private fun requiredText(node: JsonNode, field: String): String =
        requireNotNull(optionalText(node, field)) { "Refund notice $field is required" }

    private fun optionalText(node: JsonNode, field: String): String? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        require(value.isString) { "Refund notice $field must be a string" }
        return value.asString()
    }
}

class InvalidRefundNoticeSnapshotException(cause: Exception) : IllegalArgumentException("Invalid refund notice snapshot", cause)
