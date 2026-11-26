package top.foxball.shopmall.service.payment.alipay

import com.alipay.api.AbstractAlipayClient
import com.alipay.api.AlipayConfig
import com.alipay.api.DefaultAlipayClient
import com.alipay.api.FileItem
import com.alipay.api.internal.util.AbstractHttpClient
import com.alipay.api.internal.util.AlipaySignature
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.service.payMent.alipay.AlipayGateway
import top.foxball.shopmall.service.payMent.alipay.AlipayGatewayException
import top.foxball.shopmall.service.payMent.alipay.AlipayHttpsTransport
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundQuery
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundRejectedException
import top.foxball.shopmall.service.payMent.alipay.AlipaySdkConfiguration
import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlipaySdkTest {
    @Test
    fun `patched ALL SDK preserves JVM certpath restrictions in a fresh process`(@TempDir temp: Path) {
        val probe = Files.writeString(temp.resolve("CertpathProbe.java"), """
            import java.security.Security;
            class CertpathProbe {
                public static void main(String[] arguments) throws Exception {
                    var property = "jdk.certpath.disabledAlgorithms";
                    var before = Security.getProperty(property);
                    if (before == null || before.isBlank()) throw new AssertionError("Certpath policy is empty");
                    Class.forName("com.alipay.api.AbstractAlipayClient");
                    if (!before.equals(Security.getProperty(property))) {
                        throw new AssertionError("Loading the Alipay SDK changed the JVM certpath policy");
                    }
                }
            }
        """.trimIndent())
        val sdkJar = Path.of(AbstractAlipayClient::class.java.protectionDomain.codeSource.location.toURI())
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(java, "-classpath", sdkJar.toString(), probe.toString())
            .redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Certpath probe timed out")
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun `properties are always bound but gateway is conditional and rejects unsafe URLs`() {
        val runner = ApplicationContextRunner()
            .withUserConfiguration(AlipaySdkConfiguration::class.java)
            .withBean(Clock::class.java, { CLOCK })
        runner.withPropertyValues("alipay.usd-to-cny-rate-text=7.123").run { context ->
            assertNull(context.startupFailure)
            assertEquals(BigDecimal("7.123"), context.getBean(AlipayProperties::class.java).usdToCnyRate)
            assertNull(context.getBeanProvider(AlipayGateway::class.java).ifAvailable)
        }
        runner.withPropertyValues("alipay.enabled=true").run { context ->
            assertNotNull(context.startupFailure)
        }
        val enabled = runner.withPropertyValues(
            "alipay.enabled=true",
            "alipay.app-id=$APP_ID",
            "alipay.seller-id=$SELLER_ID",
            "alipay.notify-url=$NOTIFY_URL",
            "alipay.app-private-key=$merchantPrivate",
            "alipay.public-key=$alipayPublic",
            "alipay.usd-to-cny-rate-text=invalid",
        )
        enabled.run { context ->
            assertNull(context.startupFailure)
            assertNotNull(context.getBeanProvider(AlipayGateway::class.java).ifAvailable)
            assertNull(context.getBean(AlipayProperties::class.java).usdToCnyRate)
        }
        enabled.withPropertyValues(
            "alipay.gateway-url=https://openapi-sandbox.dl.alipaydev.com/gateway.do",
        ).run { context ->
            assertNull(context.startupFailure)
            assertNotNull(context.getBeanProvider(AlipayGateway::class.java).ifAvailable)
        }
        enabled.withPropertyValues("alipay.gateway-url=https://openapi.alipay.com.example.com/gateway.do").run { context ->
            assertNotNull(context.startupFailure)
        }
        enabled.withPropertyValues(
            "alipay.webhook-enabled=true",
            "alipay.notify-url=$NOTIFY_URL?extra=1",
        ).run { context ->
            assertNotNull(context.startupFailure)
        }
        // webhook 关闭（默认）时放宽校验：notify-url 可留空，仍能正常启动。
        enabled.withPropertyValues("alipay.notify-url=").run { context ->
            assertNull(context.startupFailure)
            assertNotNull(context.getBeanProvider(AlipayGateway::class.java).ifAvailable)
        }
        val checkout = enabled.withPropertyValues("alipay.checkout-enabled=true")
        for (rate in listOf("", "0", "7.123456789", "1e1", "1000000000000")) {
            checkout.withPropertyValues("alipay.usd-to-cny-rate-text=$rate").run { context ->
                assertNull(context.startupFailure)
                assertNotNull(context.getBeanProvider(AlipayGateway::class.java).ifAvailable)
                assertNull(context.getBean(AlipayProperties::class.java).usdToCnyRate)
            }
        }
        checkout.withPropertyValues("alipay.usd-to-cny-rate-text=7.12345678").run { context ->
            assertNull(context.startupFailure)
        }
    }

    @Test
    fun `SDK signs desktop and WAP GET with the same absolute deadline and trusted return URL`() {
        val (gateway, _) = gateway()
        val expiresAt = LocalDateTime.parse("2026-11-22T12:05:00")
        for ((mobile, method, product) in listOf(
            Triple(false, "alipay.trade.page.pay", "FAST_INSTANT_TRADE_PAY"),
            Triple(true, "alipay.trade.wap.pay", "QUICK_WAP_WAY"),
        )) {
            val url = gateway.createCheckout(ORDER_NO, BigDecimal("20"), expiresAt, mobile)
            assertEquals("https", url.scheme)
            assertEquals("openapi.alipay.com", url.host)
            val params = url.rawQuery.split('&').associate { value ->
                val (name, encoded) = value.split('=', limit = 2)
                name to URLDecoder.decode(encoded, Charsets.UTF_8)
            }
            assertEquals(method, params["method"])
            assertEquals("https://store.example.com/shop/orders/$ORDER_NO/payment/result", params["return_url"])
            assertEquals(NOTIFY_URL, params["notify_url"])
            assertTrue(AlipaySignature.rsaCheckV2(params.toMutableMap(), merchantPublic, "UTF-8", "RSA2"))
            val content = JsonMapper().readTree(params.getValue("biz_content"))
            assertEquals(ORDER_NO, content.path("out_trade_no").asString())
            assertEquals(product, content.path("product_code").asString())
            assertEquals("20.00", content.path("total_amount").asString())
            assertEquals("2026-11-22 20:05:00", content.path("time_expire").asString())
        }
        val currentSecond = LocalDateTime.ofInstant(CLOCK.instant(), ZoneOffset.UTC)
        for (deadline in listOf(currentSecond.minusSeconds(1), currentSecond, currentSecond.plusNanos(1))) {
            assertFailsWith<IllegalArgumentException> {
                gateway.createCheckout(ORDER_NO, BigDecimal("20"), deadline, mobile = false)
            }
        }
    }

    @Test
    fun `checkout omits notify_url when webhook is disabled`() {
        val (gateway, _) = gateway(webhookEnabled = false)
        val url = gateway.createCheckout(ORDER_NO, BigDecimal("20"), LocalDateTime.parse("2026-11-22T12:05:00"), mobile = false)
        val params = url.rawQuery.split('&').associate { value ->
            val (name, encoded) = value.split('=', limit = 2)
            name to URLDecoder.decode(encoded, Charsets.UTF_8)
        }
        assertNull(params["notify_url"])
        assertTrue(AlipaySignature.rsaCheckV2(params.toMutableMap(), merchantPublic, "UTF-8", "RSA2"))
    }

    @Test
    fun `notification verifies RSA2 without mutating caller fields`() {
        val (gateway, _) = gateway()
        val original = mapOf("app_id" to APP_ID, "out_trade_no" to ORDER_NO, "total_amount" to "20.00")
        val params = original + mapOf(
            "sign_type" to "RSA2",
            "sign" to AlipaySignature.sign(original, alipayPrivate, "UTF-8", "RSA2"),
        )
        assertTrue(gateway.verifyNotification(params))
        assertTrue("sign" in params)
        assertFalse(gateway.verifyNotification(params + ("total_amount" to "20.01")))
        assertFalse(gateway.verifyNotification(params + ("sign_type" to "RSA")))
    }

    @Test
    fun `query verifies exact signed fields and only authenticated trade not found returns null`() {
        val (gateway, transport) = gateway()
        val trade = """{"code":"10000", "out_trade_no":"$ORDER_NO","trade_no":"202611220001","trade_status":"TRADE_SUCCESS","total_amount":"20.00","trans_currency":"CNY","receipt_currency_type":"A","send_pay_date":"2026-11-22 20:01:00"}"""
        val response = signed("alipay_trade_query_response", trade)
        val notFound = """{"code":"40004","sub_code":"ACQ.TRADE_NOT_EXIST"}"""
        val invalidResults = listOf(
            response.replace("\"20.00\"", "\"20.01\""),
            """{"alipay_trade_query_response":$notFound}""",
            signed("error_response", notFound),
            signed("alipay_trade_query_response", """{"code":"40004","sub_code":"ACQ.SYSTEM_ERROR"}"""),
            signed("alipay_trade_query_response", trade.replace("\"CNY\"", "\"USD\"")),
            signed("alipay_trade_query_response", trade.replace("\"$ORDER_NO\"", "\"other-order\"")),
            signed("alipay_trade_query_response", trade.replace("\"total_amount\"", "\"app_id\":\"other-app\",\"total_amount\"")),
            signed("alipay_trade_query_response", trade.replace("\"total_amount\"", "\"trans_currency\":\"USD\",\"total_amount\"")),
            signed("alipay_trade_query_response", trade.replace("\"20.00\"", "\"100000000.01\"")),
            signed("alipay_trade_query_response", notFound.replace("}", ",\"trade_no\":\"$TRADE_NO\"}")),
            response.replace("\"sign\":", "\"sign\":\"\", \"sign\":"),
            "$response {}",
        )
        transport.responses.addAll(listOf(response, signed("alipay_trade_query_response", notFound)) + invalidResults)
        val result = assertNotNull(gateway.query(ORDER_NO))
        assertEquals(ORDER_NO, result.outTradeNo)
        assertEquals(BigDecimal("20.00"), result.totalAmount)
        assertEquals("CNY", result.currency)
        assertEquals(LocalDateTime.parse("2026-11-22T12:01:00"), result.paidAt)
        assertNull(gateway.query(ORDER_NO))
        repeat(invalidResults.size) { assertFailsWith<AlipayGatewayException> { gateway.query(ORDER_NO) } }
        assertTrue(transport.requests.first().contains("\"out_trade_no\":\"$ORDER_NO\""))
    }

    @Test
    fun `closed query retains payment evidence and zero amounts alone do not show payment`() {
        val (gateway, transport) = gateway()
        val closed = """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"$TRADE_NO","trade_status":"TRADE_CLOSED","total_amount":"20.00"}"""
        val sources = listOf(
            """"send_pay_date":"2026-11-22 20:01:00"""",
            """"buyer_pay_amount":"20.00"""",
            """"receipt_amount":20.00""",
            """"fund_bill_list":[{"amount":"20.00"}]""",
        )
        transport.responses.add(signed("alipay_trade_query_response", closed.replace("}", ""","receipt_amount":"0.00"}""")))
        for (source in sources) {
            transport.responses.add(signed("alipay_trade_query_response", closed.dropLast(1) + ",$source}"))
        }
        val contradicted = closed.replace("TRADE_CLOSED", "WAIT_BUYER_PAY").dropLast(1) + ""","buyer_pay_amount":"20.00"}"""
        transport.responses.add(signed("alipay_trade_query_response", contradicted))

        assertFalse(assertNotNull(gateway.query(ORDER_NO)).hasPaymentEvidence)
        repeat(sources.size) { assertTrue(assertNotNull(gateway.query(ORDER_NO)).hasPaymentEvidence) }
        assertFailsWith<AlipayGatewayException> { gateway.query(ORDER_NO) }
    }

    @Test
    fun `close and refunds consume signed conclusive results and use stable refund numbers`() {
        val (gateway, transport) = gateway()
        transport.responses.addAll(listOf(
            signed("alipay_trade_close_response", """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"$TRADE_NO"}"""),
            signed("alipay_trade_close_response", """{"code":"40004","sub_code":"ACQ.TRADE_HAS_CLOSE"}"""),
            signed("alipay_trade_close_response", """{"code":"40004","sub_code":"ACQ.TRADE_NOT_EXIST"}"""),
            signed("alipay_trade_close_response", """{"code":"10000","out_trade_no":"other-order","trade_no":"$TRADE_NO"}"""),
            signed("alipay_trade_close_response", """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"another-trade"}"""),
            signed("alipay_trade_refund_response", """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"$TRADE_NO"}"""),
            signed("alipay_trade_refund_response", """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"another-trade"}"""),
            signed("alipay_trade_fastpay_refund_query_response", refundResult("REFUND_SUCCESS")),
            signed("alipay_trade_fastpay_refund_query_response", refundResult("REFUND_SUCCESS")),
            signed("alipay_trade_fastpay_refund_query_response", refundResult("REFUND_PROCESSING")),
            signed("alipay_trade_fastpay_refund_query_response", refundResult("REFUND_SUCCESS").replace(REFUND_NO, "wrong")),
            signed("alipay_trade_refund_response", """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"$TRADE_NO","out_request_no":"other-refund"}"""),
            signed("alipay_trade_fastpay_refund_query_response", refundResult("REFUND_SUCCESS").replace("\"refund_status\":\"REFUND_SUCCESS\",", "")),
            signed("alipay_trade_fastpay_refund_query_response", """{"code":"40004","sub_code":"ACQ.REFUND_NOT_EXIST"}"""),
            signed("alipay_trade_fastpay_refund_query_response", """{"code":"40004","sub_code":"ACQ.REFUND_NOT_EXIST","refund_currency":"USD"}"""),
        ))
        assertTrue(gateway.close(ORDER_NO, TRADE_NO))
        assertTrue(transport.requests.first().contains("\"trade_no\":\"$TRADE_NO\""))
        assertFalse(gateway.close(ORDER_NO, TRADE_NO))
        repeat(3) { assertFailsWith<AlipayGatewayException> { gateway.close(ORDER_NO, TRADE_NO) } }
        gateway.refund(ORDER_NO, REFUND_NO, BigDecimal("20.00"), expectedTradeNo = TRADE_NO)
        assertEquals(6, transport.requests.size)
        assertFailsWith<AlipayGatewayException> {
            gateway.refund(ORDER_NO, REFUND_NO, BigDecimal("20.00"), expectedTradeNo = TRADE_NO)
        }
        assertEquals(
            AlipayRefundQuery.Confirmed(BigDecimal("20.00")),
            gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO),
        )
        assertFailsWith<AlipayGatewayException> {
            gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = "another-trade")
        }
        assertEquals(AlipayRefundQuery.Processing, gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO))
        assertFailsWith<AlipayGatewayException> { gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO) }
        assertFailsWith<AlipayGatewayException> {
            gateway.refund(ORDER_NO, REFUND_NO, BigDecimal("20.00"), expectedTradeNo = TRADE_NO)
        }
        assertEquals(AlipayRefundQuery.Unconfirmed, gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO))
        assertNull(gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO))
        assertFailsWith<AlipayGatewayException> { gateway.queryRefund(ORDER_NO, REFUND_NO, expectedTradeNo = TRADE_NO) }
        for ((index, request) in transport.requests.drop(5).withIndex()) {
            val content = JsonMapper().readTree(request)
            assertEquals(REFUND_NO, content.path("out_request_no").asString())
            assertEquals(if (index == 3) "another-trade" else TRADE_NO, content.path("trade_no").asString())
        }
    }

    @Test
    fun `only signed and correctly bound refund rejections are terminal`() {
        val (gateway, transport) = gateway()
        val name = "alipay_trade_refund_response"
        val finished = """{"code":"40004","sub_code":"ACQ.TRADE_HAS_FINISHED"}"""
        transport.responses.addAll(listOf(
            signed(name, finished),
            signed(name, """{"code":"40004","sub_code":"ACQ.TRADE_NOT_ALLOW_REFUND","out_request_no":"$REFUND_NO"}"""),
            signed(name, """{"code":"40004","sub_code":"ACQ.SYSTEM_ERROR"}"""),
            signed(name, """{"code":"40004","sub_code":"ACQ.SELLER_BALANCE_NOT_ENOUGH"}"""),
            signed(name, """{"code":"40004","sub_code":"ACQ.DISCORDANT_REPEAT_REQUEST"}"""),
            signed(name, """{"code":"40004","sub_code":"ACQ.TRADE_HAS_FINISHED","out_request_no":"other-refund"}"""),
            signed(name, finished.replace("40004", "20000")),
            """{"$name":$finished,"sign":"invalid"}""",
        ))

        for (expectedCode in listOf("ACQ.TRADE_HAS_FINISHED", "ACQ.TRADE_NOT_ALLOW_REFUND")) {
            val rejected = assertFailsWith<AlipayRefundRejectedException> {
                gateway.refund(ORDER_NO, REFUND_NO, BigDecimal("20.00"), TRADE_NO)
            }
            assertEquals(expectedCode, rejected.rejectionCode)
        }
        repeat(6) {
            val unverified = assertFailsWith<AlipayGatewayException> {
                gateway.refund(ORDER_NO, REFUND_NO, BigDecimal("20.00"), TRADE_NO)
            }
            assertFalse(unverified is AlipayRefundRejectedException)
        }
    }

    @Test
    fun `transport refuses HTTP and gateway authority or path changes`() {
        val transport = AlipayHttpsTransport(GATEWAY)
        for (target in listOf(
            "http://openapi.alipay.com/gateway.do",
            "https://openapi.alipay.com.example.com/gateway.do",
            "https://openapi.alipay.com/other",
            "https://openapi.alipay.com:443/gateway.do",
        )) {
            assertFailsWith<IOException> { transport.doPost(target, emptyMap(), "UTF-8", null) }
        }
    }

    private fun gateway(webhookEnabled: Boolean = true): Pair<AlipayGateway, TestTransport> {
        val properties = AlipayProperties().apply {
            enabled = true
            checkoutEnabled = true
            wapEnabled = true
            this.webhookEnabled = webhookEnabled
            appId = APP_ID
            sellerId = SELLER_ID
            storefrontBaseUrl = URI.create("https://store.example.com/shop/")
            notifyUrl = URI.create(NOTIFY_URL)
        }
        val transport = TestTransport()
        val client = DefaultAlipayClient(AlipayConfig().apply {
            serverUrl = GATEWAY.toString()
            appId = APP_ID
            format = "json"
            charset = "UTF-8"
            signType = "RSA2"
            privateKey = merchantPrivate
            alipayPublicKey = alipayPublic
            customizedHttpClient = transport
        })
        return AlipayGateway(client, properties, alipayPublic, CLOCK) to transport
    }

    private fun signed(response: String, payload: String): String {
        val signature = AlipaySignature.sign(payload, alipayPrivate, "UTF-8", "RSA2")
        return """{"$response":$payload,"sign":"$signature"}"""
    }

    private fun refundResult(status: String) =
        """{"code":"10000","out_trade_no":"$ORDER_NO","trade_no":"$TRADE_NO","out_request_no":"$REFUND_NO","refund_status":"$status","refund_amount":"20.00"}"""

    private class TestTransport : AbstractHttpClient() {
        val responses = ArrayDeque<String>()
        val requests = mutableListOf<String>()

        override fun doPost(url: String, params: Map<String, String>, charset: String, headers: Map<String, String>?): String {
            requests += params.getValue("biz_content")
            return responses.removeFirst()
        }

        override fun doPost(
            url: String,
            params: Map<String, String>,
            fileParams: Map<String, FileItem>,
            charset: String,
            headers: Map<String, String>?,
        ): String = error("Unexpected multipart call")
    }

    private companion object {
        const val APP_ID = "2026112200000001"
        const val SELLER_ID = "2088000000000001"
        const val NOTIFY_URL = "https://api.example.com/api/payments/alipay/webhook"
        const val ORDER_NO = "ORDER_1234"
        const val REFUND_NO = "REFUND_1234"
        const val TRADE_NO = "202611220001"
        val GATEWAY: URI = URI.create("https://openapi.alipay.com/gateway.do")
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-11-22T12:00:00Z"), ZoneOffset.UTC)
        val merchantKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val alipayKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val merchantPrivate: String = Base64.getEncoder().encodeToString(merchantKeys.private.encoded)
        val merchantPublic: String = Base64.getEncoder().encodeToString(merchantKeys.public.encoded)
        val alipayPrivate: String = Base64.getEncoder().encodeToString(alipayKeys.private.encoded)
        val alipayPublic: String = Base64.getEncoder().encodeToString(alipayKeys.public.encoded)
    }
}
