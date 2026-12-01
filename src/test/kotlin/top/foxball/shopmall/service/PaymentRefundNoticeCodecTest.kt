package top.foxball.shopmall.service

import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.format.DateTimeParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PaymentRefundNoticeCodecTest {
    private val notice = PaymentRefundNotice(
        orderId = 42,
        refundAttemptKey = "attempt_A",
        refund = PaymentRefund(
            providerRefundId = "re_A",
            providerPaymentId = "pi_order",
            amount = PaymentAmount(BigDecimal("12345678901234567890.1234500"), "USD"),
            status = PaymentRefundStatus.SUCCEEDED,
            rawStatus = "succeeded",
        ),
        requestedAt = LocalDateTime.parse("2026-11-21T09:10:11.123456789"),
        confirmedAt = LocalDateTime.parse("2026-11-21T09:11:12.987654321"),
        reason = "退款 \"原因\" & <details>",
        reasonDetail = "第一行\nsecond line\\path",
        paymentProvider = "stripe",
    )

    @Test
    fun `codec preserves immutable refund details decimal precision and ISO local timestamps`() {
        val payload = PaymentRefundNoticeCodec.encode(notice)
        val root = JsonMapper().readTree(payload)

        assertEquals(notice, PaymentRefundNoticeCodec.decode(payload))
        assertEquals("12345678901234567890.1234500", root.get("refund").get("amount").get("value").asString())
        assertEquals("2026-11-21T09:10:11.123456789", root.get("requestedAt").asString())
        assertEquals("2026-11-21T09:11:12.987654321", root.get("confirmedAt").asString())
        assertEquals("stripe", root.get("paymentProvider").asString())
    }

    @Test
    fun `codec reads refund snapshots saved before the payment provider field`() {
        val payload = PaymentRefundNoticeCodec.encode(notice).replace("\"paymentProvider\":\"stripe\",", "")
        assertEquals(notice.copy(paymentProvider = null), PaymentRefundNoticeCodec.decode(payload))
    }

    @Test
    fun `codec preserves absent optional fields and all refund states`() {
        PaymentRefundStatus.entries.forEach { status ->
            val optionalNotice = notice.copy(
                refundAttemptKey = null,
                refund = notice.refund.copy(status = status, rawStatus = null),
                requestedAt = null,
                confirmedAt = null,
                reason = null,
                reasonDetail = null,
            )

            assertEquals(optionalNotice, PaymentRefundNoticeCodec.decode(PaymentRefundNoticeCodec.encode(optionalNotice)))
        }
    }

    @Test
    fun `legacy order id payload cannot be decoded as a refund snapshot`() {
        assertFailsWith<IllegalArgumentException> { PaymentRefundNoticeCodec.decode("""{"orderId":42}""") }
    }

    @Test
    fun `codec rejects invalid refund identity and malformed mandatory fields`() {
        val payload = PaymentRefundNoticeCodec.encode(notice)
        listOf(
            payload.replace("\"orderId\":42", "\"orderId\":\"42\""),
            payload.replace("\"orderId\":42", "\"orderId\":42.5"),
            payload.replace("\"orderId\":42", "\"orderId\":9223372036854775808"),
            payload.replace("\"orderId\":42", "\"orderId\":0"),
            payload.replace("\"providerRefundId\":\"re_A\"", "\"providerRefundId\":\"\""),
            payload.replace("\"providerPaymentId\":\"pi_order\"", "\"providerPaymentId\":null"),
            payload.replace("\"status\":\"SUCCEEDED\"", "\"status\":\"NOT_A_STATE\""),
            payload.replace("\"currency\":\"USD\"", "\"currency\":\"usd\""),
            payload.replace("\"value\":\"12345678901234567890.1234500\"", "\"value\":\"0.00\""),
        ).forEach { malformed ->
            assertFailsWith<IllegalArgumentException> { PaymentRefundNoticeCodec.decode(malformed) }
        }
    }

    @Test
    fun `codec rejects offset timestamps rather than silently changing the snapshot date`() {
        val payload = PaymentRefundNoticeCodec.encode(notice)
            .replace("2026-11-21T09:10:11.123456789", "2026-11-21T09:10:11+08:00")

        assertFailsWith<DateTimeParseException> { PaymentRefundNoticeCodec.decode(payload) }
    }
}
