package top.foxball.shopmall.service.payMent.alipay

import com.alipay.api.msg.AlipayMsgClient
import com.alipay.api.msg.MsgHandler
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService

/**
 * 开放平台消息服务：与支付宝建立基于 WebSocket 的长连接订阅通道，实时接收「From 蚂蚁」交易消息以确认收款。
 *
 * 相比异步 HTTP 回调，长连接由官方 SDK 处理通信、验签与自动重连（0–10s），无需公网 HTTPS 端点与证书。
 * 仅当 alipay.enabled=true 且 alipay.message-subscription-enabled=true 时启用；收款仍以服务端轮询查单兜底。
 */
@Component
@ConditionalOnProperty(prefix = "alipay", name = ["enabled", "message-subscription-enabled"], havingValue = "true")
class AlipayMessageSubscriber(
    private val properties: AlipayProperties,
    private val payments: AlipayOrderPaymentService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
        val host = properties.openchannelHost.trim()
        require(host.isNotEmpty() && host.none(Char::isWhitespace)) {
            "ALIPAY_OPENCHANNEL_HOST must be a non-empty host without whitespace"
        }
        // 相同 appId 对应同一实例；所有 setXX 必须在 connect() 之前调用，connect() 仅调用一次，之后由 SDK 自动重连。
        val client = AlipayMsgClient.getInstance(properties.appId)
        try {
            client.setConnector(host)
            client.setSecurityConfig(
                "RSA2",
                properties.appPrivateKey.filterNot(Char::isWhitespace),
                properties.publicKey.filterNot(Char::isWhitespace),
            )
            client.setCharset("UTF-8")
            client.setMessageHandler(MsgHandler { _, msgId, bizContent -> handle(msgId, bizContent) })
            client.connect()
            log.info("Alipay message subscription connected via {}", host)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            log.error("Alipay message subscription interrupted while connecting via {}", host)
        } catch (ex: Exception) {
            // 首次建连失败不阻断应用启动：收款由轮询查单兜底；修复网络/配置后重启进程即可重连。
            log.error("Alipay message subscription failed to connect via {}: {}", host, ex.javaClass.simpleName)
        }
    }

    private fun handle(msgId: String, bizContent: String) {
        // onMessage 不抛异常即视为消费成功。非交易/非本应用订单由 acceptTradeMessage 返回 false，直接视为已消费，
        // 不抛异常避免无意义重投；仅瞬时异常（如数据库不可用）会从事务中抛出并上抛，交由 SDK 重投。
        if (!payments.acceptTradeMessage(msgId, bizContent)) {
            log.debug("Alipay trade message ignored msgId={}", msgId)
        }
    }
}
