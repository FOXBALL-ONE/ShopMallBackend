package top.foxball.shopmall.service.payMent.alipay

import com.alipay.api.AlipayClient
import com.alipay.api.AlipayRequest
import com.alipay.api.AlipayResponse
import com.alipay.api.domain.AlipayTradeCloseModel
import com.alipay.api.domain.AlipayTradeFastpayRefundQueryModel
import com.alipay.api.domain.AlipayTradePagePayModel
import com.alipay.api.domain.AlipayTradeQueryModel
import com.alipay.api.domain.AlipayTradeRefundModel
import com.alipay.api.domain.AlipayTradeWapPayModel
import com.alipay.api.internal.util.AlipaySignature
import com.alipay.api.request.AlipayTradeCloseRequest
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest
import com.alipay.api.request.AlipayTradePagePayRequest
import com.alipay.api.request.AlipayTradeQueryRequest
import com.alipay.api.request.AlipayTradeRefundRequest
import com.alipay.api.request.AlipayTradeWapPayRequest
import tools.jackson.core.JsonToken
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

data class AlipayTrade(
    val outTradeNo: String,
    val tradeNo: String,
    val status: String,
    val totalAmount: BigDecimal,
    val paidAt: LocalDateTime?,
    val currency: String = "CNY",
    val fundsReported: Boolean = false,
    val receiptAmount: BigDecimal? = null,
    val additionalStatus: String? = null,
    val refundAmountReported: BigDecimal? = null,
) {
    val hasPaymentEvidence: Boolean
        get() = paidAt != null || fundsReported
}

open class AlipayGatewayException(message: String) : RuntimeException(message)

class AlipayRefundRejectedException(val rejectionCode: String) :
    AlipayGatewayException("Alipay rejected the refund: $rejectionCode")

sealed interface AlipayRefundQuery {
    data class Confirmed(val amount: BigDecimal) : AlipayRefundQuery
    data object Processing : AlipayRefundQuery
    data object Unconfirmed : AlipayRefundQuery
}

class AlipayGateway internal constructor(
    private val client: AlipayClient,
    private val properties: AlipayProperties,
    private val publicKey: String,
    private val clock: Clock,
) {
    fun createCheckout(orderNo: String, amount: BigDecimal, expiresAt: LocalDateTime, mobile: Boolean): URI {
        require(properties.checkoutEnabled && (!mobile || properties.wapEnabled)) { "Alipay checkout is disabled" }
        require(ORDER_NO.matches(orderNo)) { "Invalid Alipay merchant order number" }
        require(expiresAt.withNano(0).isAfter(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))) {
            "Alipay checkout deadline has passed"
        }
        val totalAmount = amount.paymentAmount()
        val timeExpire = expiresAt.atOffset(ZoneOffset.UTC).atZoneSameInstant(ALIPAY_ZONE).format(ALIPAY_DATETIME)
        val returnUrl = "${properties.storefrontBaseUrl.toASCIIString().trimEnd('/')}/orders/$orderNo/payment/result"
        // webhook 临时关闭时不下发 notify_url，避免支付宝异步回调打到已下线的端点；收款改由服务端轮询查单确认。
        val notifyUrl = if (properties.webhookEnabled) requireNotNull(properties.notifyUrl).toASCIIString() else null
        val request = if (mobile) {
            AlipayTradeWapPayRequest().apply {
                setReturnUrl(returnUrl)
                notifyUrl?.let { setNotifyUrl(it) }
                setBizModel(AlipayTradeWapPayModel().apply {
                    outTradeNo = orderNo
                    this.totalAmount = totalAmount
                    this.timeExpire = timeExpire
                    subject = "Order $orderNo"
                    productCode = "QUICK_WAP_WAY"
                    sellerId = properties.sellerId
                })
            }
        } else {
            AlipayTradePagePayRequest().apply {
                setReturnUrl(returnUrl)
                notifyUrl?.let { setNotifyUrl(it) }
                setBizModel(AlipayTradePagePayModel().apply {
                    outTradeNo = orderNo
                    this.totalAmount = totalAmount
                    this.timeExpire = timeExpire
                    subject = "Order $orderNo"
                    productCode = "FAST_INSTANT_TRADE_PAY"
                })
            }
        }
        return try {
            URI.create(client.pageExecute(request, "GET").body).also {
                check(it.matchesAlipayGateway(properties.gatewayUrl) && !it.rawQuery.isNullOrBlank())
            }
        } catch (_: Exception) {
            throw AlipayGatewayException("Could not create an Alipay checkout URL")
        }
    }

    fun query(orderNo: String): AlipayTrade? {
        require(ORDER_NO.matches(orderNo)) { "Invalid Alipay merchant order number" }
        val result = execute(AlipayTradeQueryRequest().apply {
            setBizModel(AlipayTradeQueryModel().apply { outTradeNo = orderNo })
        })
        if (result.isBusinessError("ACQ.TRADE_NOT_EXIST")) {
            result.requireMatchingOrder(orderNo, required = false)
            if (result.has("trade_no") || result.has("trade_status")) {
                throw AlipayGatewayException("Alipay returned conflicting trade information")
            }
            return null
        }
        result.requireSuccess()
        result.requireMatchingOrder(orderNo)
        result.requireDomesticCurrencies("currency", "trans_currency", "pay_currency", "settle_currency")
        if (result.has("seller_id") && result.requiredText("seller_id") != properties.sellerId) {
            throw AlipayGatewayException("Alipay returned a different merchant")
        }
        if (result.has("app_id") && result.requiredText("app_id") != properties.appId) {
            throw AlipayGatewayException("Alipay returned a different application")
        }
        val status = result.requiredText("trade_status")
        if (status !in TRADE_STATUSES) throw AlipayGatewayException("Unrecognized Alipay trade status")
        val paidAt = if (result.has("send_pay_date")) {
            try {
                parseAlipayPaymentTime(result.requiredText("send_pay_date"))
            } catch (_: java.time.DateTimeException) {
                throw AlipayGatewayException("Invalid Alipay payment time")
            }
        } else {
            null
        }
        val reportedAmounts = (PAYMENT_AMOUNT_FIELDS + "refund_fee").mapNotNull { field ->
            val value = result.get(field)?.takeUnless(JsonNode::isNull) ?: return@mapNotNull null
            if (!value.isString && !value.isNumber) throw AlipayGatewayException("Invalid Alipay $field")
            val amount = if (value.isString) value.asString() else value.toString()
            if (!AMOUNT.matches(amount)) throw AlipayGatewayException("Invalid Alipay $field")
            field to amount.toBigDecimal()
        }.toMap()
        val fundBills = result.get("fund_bill_list")?.takeUnless(JsonNode::isNull)
        if (fundBills != null && !fundBills.isArray) throw AlipayGatewayException("Invalid Alipay fund_bill_list")
        val additionalStatus = result.optionalText("additional_status")
        val fundsReported = reportedAmounts.values.any { it.signum() > 0 } || (fundBills != null && !fundBills.isEmpty) ||
            additionalStatus == "SELLER_NOT_RECEIVED"
        if (status == "WAIT_BUYER_PAY" && (paidAt != null || fundsReported)) {
            throw AlipayGatewayException("Alipay returned payment evidence for a trade awaiting payment")
        }
        return AlipayTrade(
            orderNo, result.requiredText("trade_no"), status, result.positiveAmount("total_amount"), paidAt,
            fundsReported = fundsReported,
            receiptAmount = reportedAmounts["receipt_amount"], additionalStatus = additionalStatus,
            refundAmountReported = reportedAmounts["refund_fee"],
        )
    }

    fun close(orderNo: String, expectedTradeNo: String): Boolean {
        require(ORDER_NO.matches(orderNo)) { "Invalid Alipay merchant order number" }
        val result = execute(AlipayTradeCloseRequest().apply {
            setBizModel(AlipayTradeCloseModel().apply {
                outTradeNo = orderNo
                tradeNo = expectedTradeNo
            })
        })
        if (result.isBusinessError("ACQ.TRADE_HAS_CLOSE")) {
            result.requireMatchingOrder(orderNo, required = false)
            if (result.has("trade_no")) result.requireMatchingTrade(expectedTradeNo)
            return false
        }
        result.requireSuccess()
        result.requireMatchingOrder(orderNo)
        if (result.requiredText("trade_no") != expectedTradeNo) {
            throw AlipayGatewayException("Alipay closed a different trade")
        }
        return true
    }

    fun verifyNotification(params: Map<String, String>): Boolean {
        if (params["sign_type"] != ALIPAY_SIGN_TYPE || params["sign"].isNullOrBlank()) return false
        return try {
            AlipaySignature.rsaCheckV1(params.toMutableMap(), publicKey, ALIPAY_CHARSET, ALIPAY_SIGN_TYPE)
        } catch (_: Exception) {
            false
        }
    }

    fun refund(orderNo: String, refundNo: String, amount: BigDecimal, expectedTradeNo: String? = null) {
        require(ORDER_NO.matches(orderNo)) { "Invalid Alipay merchant order number" }
        require(REFUND_NO.matches(refundNo)) { "Invalid Alipay merchant refund number" }
        val requestedAmount = amount.paymentAmount()
        val result = execute(AlipayTradeRefundRequest().apply {
            setBizModel(AlipayTradeRefundModel().apply {
                outTradeNo = orderNo
                tradeNo = expectedTradeNo
                outRequestNo = refundNo
                refundAmount = requestedAmount
            })
        })
        if (result.isBusinessError("ACQ.TRADE_HAS_FINISHED", "ACQ.TRADE_NOT_ALLOW_REFUND")) {
            result.requireMatchingOrder(orderNo, required = false)
            if (result.has("trade_no")) result.requireMatchingTrade(expectedTradeNo)
            result.requireMatchingRefund(refundNo, required = false)
            result.requireDomesticCurrencies("currency", "refund_currency", "trans_currency")
            throw AlipayRefundRejectedException(result.requiredText("sub_code"))
        }
        result.requireSuccess()
        result.requireMatchingOrder(orderNo)
        result.requireMatchingTrade(expectedTradeNo)
        result.requireMatchingRefund(refundNo, required = false)
        result.requireDomesticCurrencies("currency", "refund_currency")
    }

    fun queryRefund(
        orderNo: String, refundNo: String, expectedTradeNo: String? = null, requireExistingTrade: Boolean = false,
    ): AlipayRefundQuery? {
        require(ORDER_NO.matches(orderNo)) { "Invalid Alipay merchant order number" }
        require(REFUND_NO.matches(refundNo)) { "Invalid Alipay merchant refund number" }
        val result = execute(AlipayTradeFastpayRefundQueryRequest().apply {
            setBizModel(AlipayTradeFastpayRefundQueryModel().apply {
                outTradeNo = orderNo
                tradeNo = expectedTradeNo
                outRequestNo = refundNo
            })
        })
        if (result.isBusinessError("ACQ.TRADE_NOT_EXIST", "ACQ.REFUND_NOT_EXIST")) {
            result.requireMatchingOrder(orderNo, required = false)
            result.requireMatchingRefund(refundNo, required = false)
            if (result.has("trade_no")) result.requireMatchingTrade(expectedTradeNo)
            result.requireDomesticCurrencies("currency", "refund_currency", "trans_currency")
            if (requireExistingTrade && (result.isBusinessError("ACQ.TRADE_NOT_EXIST") ||
                    result.has("refund_amount") || result.has("refund_status"))) {
                throw AlipayGatewayException("Alipay returned conflicting refund information")
            }
            return null
        }
        result.requireSuccess()
        result.requireMatchingOrder(orderNo)
        result.requireMatchingRefund(refundNo)
        result.requireMatchingTrade(expectedTradeNo)
        result.requireDomesticCurrencies("currency", "refund_currency", "trans_currency")
        return when (result.optionalText("refund_status")) {
            "REFUND_SUCCESS" -> AlipayRefundQuery.Confirmed(result.positiveAmount("refund_amount"))
            "REFUND_PROCESSING" -> AlipayRefundQuery.Processing
            null, "" -> AlipayRefundQuery.Unconfirmed
            else -> throw AlipayGatewayException("Unrecognized Alipay refund status")
        }
    }

    private fun <T : AlipayResponse> execute(request: AlipayRequest<T>): JsonNode {
        try {
            val body = client.execute(request).body
            val responseName = request.apiMethodName.replace('.', '_') + "_response"
            val envelope = RESPONSE_JSON.readTree(body)
            check(envelope.isObject)
            check(!envelope.has("error_response") || !envelope.has(responseName))
            val payloadName = if (envelope.has(responseName)) responseName else "error_response"
            val result = envelope.path(payloadName)
            val signature = envelope.path("sign")
            check(result.isObject && signature.isString)
            val signedContent = RESPONSE_JSON.createParser(body).use { parser ->
                check(parser.nextToken() == JsonToken.START_OBJECT)
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    val name = parser.currentName()
                    val token = parser.nextToken()
                    if (name == payloadName) {
                        check(token == JsonToken.START_OBJECT)
                        val start = parser.currentTokenLocation().charOffset.toInt()
                        parser.skipChildren()
                        val end = parser.currentLocation().charOffset.toInt()
                        return@use body.substring(start, end)
                    }
                    parser.skipChildren()
                }
                error("Missing signed Alipay payload")
            }
            check(AlipaySignature.rsaCheck(signedContent, signature.asString(), publicKey, ALIPAY_CHARSET, ALIPAY_SIGN_TYPE))
            if (payloadName != responseName) throw AlipayGatewayException("Alipay did not confirm the operation")
            return result
        } catch (exception: AlipayGatewayException) {
            throw exception
        } catch (_: Exception) {
            throw AlipayGatewayException("Alipay ${request.apiMethodName} returned no verifiable result")
        }
    }

    private fun JsonNode.isBusinessError(vararg codes: String): Boolean =
        requiredText("code") == "40004" && optionalText("sub_code") in codes

    private fun JsonNode.requireSuccess() {
        if (requiredText("code") != "10000" || !optionalText("sub_code").isNullOrEmpty()) {
            throw AlipayGatewayException("Alipay did not confirm the operation")
        }
    }

    private fun JsonNode.requireMatchingOrder(orderNo: String, required: Boolean = true) {
        if ((required || has("out_trade_no")) && requiredText("out_trade_no") != orderNo) {
            throw AlipayGatewayException("Alipay returned a different merchant order number")
        }
    }

    private fun JsonNode.requireMatchingTrade(expectedTradeNo: String?) {
        val tradeNo = requiredText("trade_no")
        if (expectedTradeNo != null && tradeNo != expectedTradeNo) {
            throw AlipayGatewayException("Alipay returned a different channel trade number")
        }
    }

    private fun JsonNode.requireMatchingRefund(refundNo: String, required: Boolean = true) {
        if ((required || has("out_request_no")) && requiredText("out_request_no") != refundNo) {
            throw AlipayGatewayException("Alipay returned a different merchant refund number")
        }
    }

    private fun JsonNode.requireDomesticCurrencies(vararg fields: String) {
        if (fields.any { has(it) && requiredText(it) != "CNY" }) {
            throw AlipayGatewayException("Alipay returned a currency other than CNY")
        }
    }

    private fun JsonNode.requiredText(field: String): String {
        return optionalText(field)?.takeIf(String::isNotBlank)
            ?: throw AlipayGatewayException("Missing or invalid Alipay $field")
    }

    private fun JsonNode.optionalText(field: String): String? {
        val value = get(field) ?: return null
        if (value.isNull) return null
        if (!value.isString) throw AlipayGatewayException("Invalid Alipay $field")
        return value.asString()
    }

    private fun JsonNode.positiveAmount(field: String): BigDecimal {
        val value = requiredText(field)
        if (!AMOUNT.matches(value)) throw AlipayGatewayException("Invalid Alipay amount")
        return value.toBigDecimal().setScale(2).takeIf { it.signum() > 0 && it <= MAX_AMOUNT }
            ?: throw AlipayGatewayException("Invalid Alipay amount")
    }

    private fun BigDecimal.paymentAmount(): String {
        val amount = setScale(2, RoundingMode.UNNECESSARY).toPlainString()
        require(signum() > 0 && this <= MAX_AMOUNT) { "Alipay amount must be between 0.01 and 100000000.00 CNY" }
        return amount
    }

    private companion object {
        val ORDER_NO = Regex("[A-Za-z0-9_-]{1,64}")
        val REFUND_NO = Regex("[A-Za-z0-9_-]{1,64}")
        val AMOUNT = Regex("[0-9]{1,9}(?:\\.[0-9]{1,2})?")
        val MAX_AMOUNT = BigDecimal("100000000.00")
        val PAYMENT_AMOUNT_FIELDS = listOf("receipt_amount", "buyer_pay_amount", "point_amount")
        val TRADE_STATUSES = setOf("WAIT_BUYER_PAY", "TRADE_CLOSED", "TRADE_SUCCESS", "TRADE_FINISHED")
        val RESPONSE_JSON: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    }
}

private val ALIPAY_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
private val ALIPAY_DATETIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    .withResolverStyle(ResolverStyle.STRICT)

internal fun parseAlipayPaymentTime(value: String): LocalDateTime =
    LocalDateTime.parse(value, ALIPAY_DATETIME).atZone(ALIPAY_ZONE)
        .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
