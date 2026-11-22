package top.foxball.shopmall.service.payMent.alipay

import com.alipay.api.AlipayConfig
import com.alipay.api.DefaultAlipayClient
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.math.BigDecimal
import java.net.URI
import java.security.KeyFactory
import java.security.interfaces.RSAKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.util.Base64

@ConfigurationProperties("alipay")
class AlipayProperties {
    var enabled = false
    var checkoutEnabled = false
    var wapEnabled = false
    var gatewayExpiryVerified = false
    var appId = ""
    var sellerId = ""
    var storefrontBaseUrl: URI = URI.create("http://localhost:8088")
    var usdToCnyRateText = ""
    val usdToCnyRate: BigDecimal?
        get() = usdToCnyRateText.trim().takeIf(DECIMAL_RATE::matches)
            ?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it < MAX_RATE_EXCLUSIVE }
    var appPrivateKey = ""
    var publicKey = ""
    var gatewayUrl: URI = URI.create("https://openapi.alipay.com/gateway.do")
    var notifyUrl: URI? = null
    var connectTimeoutMs = 3000
    var readTimeoutMs = 5000

    // 临时关闭异步回调：false 时不加载 Webhook 端点、下单不下发 notify_url，仅靠服务端轮询查单确认收款。
    var webhookEnabled = false
    // 开放平台消息服务：true 时建立 WebSocket 长连接订阅「From 蚂蚁」交易消息，实时确认收款（轮询作为兜底）。
    var messageSubscriptionEnabled = false
    // 长连接订阅通道地址，沙箱默认 openchannel-sandbox.dl.alipaydev.com，生产用 openchannel.alipay.com。
    var openchannelHost = "openchannel-sandbox.dl.alipaydev.com"
    // 待支付订单查单轮询间隔（秒），恢复任务按此间隔对单个订单发起支付宝查单。
    var reconcileIntervalSeconds = 5L
    // 单个待支付订单最多轮询查单次数，超过后停止查询（仍可由订单超时流程处理关单）。
    var maxReconcileAttempts = 50

    companion object {
        const val WEBHOOK_PATH = "/api/payments/alipay/webhook"
        private val DECIMAL_RATE = Regex("[0-9]+(?:\\.[0-9]{1,8})?")
        private val MAX_RATE_EXCLUSIVE = BigDecimal("1000000000000")
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AlipayProperties::class)
class AlipaySdkConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "alipay", name = ["enabled"], havingValue = "true")
    fun alipayGateway(properties: AlipayProperties, clock: Clock): AlipayGateway {
        require(properties.appId.matches(Regex("[0-9]{16}"))) { "ALIPAY_APP_ID must contain 16 digits" }
        require(properties.sellerId.matches(Regex("2088[0-9]{12}"))) { "ALIPAY_SELLER_ID must be a 16-digit merchant PID starting with 2088" }
        val gateway = properties.gatewayUrl
        require(
            gateway.isCleanHttps() && gateway.port == -1 && gateway.host in OFFICIAL_HOSTS &&
                gateway.rawPath == "/gateway.do",
        ) { "ALIPAY_GATEWAY_URL must be an official Alipay HTTPS gateway ending in /gateway.do" }
        val notify = properties.notifyUrl
        require(!properties.webhookEnabled || (notify != null && notify.isCleanHttps() && notify.rawPath == AlipayProperties.WEBHOOK_PATH)) {
            "ALIPAY_NOTIFY_URL must be an HTTPS URL ending in ${AlipayProperties.WEBHOOK_PATH} with no query or fragment"
        }
        require(properties.reconcileIntervalSeconds > 0 && properties.maxReconcileAttempts > 0) {
            "ALIPAY_RECONCILE_INTERVAL_SECONDS and ALIPAY_MAX_RECONCILE_ATTEMPTS must be positive"
        }
        val storefront = properties.storefrontBaseUrl
        val localStorefront = storefront.scheme == "http" && storefront.host in setOf("localhost", "127.0.0.1", "[::1]")
        require(
            (storefront.isCleanHttps() || localStorefront && storefront.hasCleanAuthority()) &&
                storefront.normalize() == storefront,
        ) { "STOREFRONT_BASE_URL must be a trusted HTTPS URL or a loopback HTTP URL with no query or fragment" }
        require(properties.connectTimeoutMs > 0 && properties.readTimeoutMs > 0) {
            "ALIPAY_CONNECT_TIMEOUT_MS and ALIPAY_READ_TIMEOUT_MS must be positive"
        }
        val privateKey = properties.appPrivateKey.filterNot(Char::isWhitespace)
        val publicKey = properties.publicKey.filterNot(Char::isWhitespace)
        val keyFactory = KeyFactory.getInstance("RSA")
        require(runCatching {
            val key = keyFactory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey))) as RSAKey
            key.modulus.bitLength() >= 2048
        }.getOrDefault(false)) { "ALIPAY_APP_PRIVATE_KEY must be a Base64 PKCS#8 RSA private key of at least 2048 bits" }
        require(runCatching {
            val key = keyFactory.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))) as RSAKey
            key.modulus.bitLength() >= 2048
        }.getOrDefault(false)) { "ALIPAY_PUBLIC_KEY must be a Base64 X.509 RSA public key of at least 2048 bits" }

        val client = DefaultAlipayClient(AlipayConfig().apply {
            serverUrl = gateway.toASCIIString()
            appId = properties.appId
            format = "json"
            charset = ALIPAY_CHARSET
            signType = ALIPAY_SIGN_TYPE
            this.privateKey = privateKey
            alipayPublicKey = publicKey
            connectTimeout = properties.connectTimeoutMs
            readTimeout = properties.readTimeoutMs
            customizedHttpClient = AlipayHttpsTransport(gateway)
        })
        return AlipayGateway(client, properties, publicKey, clock)
    }

    private fun URI.isCleanHttps() = scheme == "https" && hasCleanAuthority()

    private fun URI.hasCleanAuthority() =
        host != null && rawUserInfo == null && rawQuery == null && rawFragment == null

    private companion object {
        val OFFICIAL_HOSTS = setOf("openapi.alipay.com", "openapi-sandbox.dl.alipaydev.com", "openapi.alipaydev.com")
    }
}

internal const val ALIPAY_CHARSET = "UTF-8"
internal const val ALIPAY_SIGN_TYPE = "RSA2"
