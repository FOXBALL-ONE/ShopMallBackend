package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.domain.Persistable
import java.math.BigDecimal
import java.time.LocalDateTime

@Entity
@Table(name = "alipay_webhook_events")
class AlipayWebhookEvent(
    @Id
    @Column(name = "notification_key", length = 161)
    val notificationKey: String,

    @Column(name = "order_no", nullable = false, length = 32)
    val orderNo: String,

    @Column(name = "trade_no", nullable = false, length = 64)
    val tradeNo: String,

    @Column(name = "trade_status", nullable = false, length = 32)
    val tradeStatus: String,

    @Column(name = "total_amount", nullable = false, precision = 12, scale = 2)
    val totalAmount: BigDecimal,

    @Column(name = "notice_digest", nullable = false, length = 64)
    val noticeDigest: String,

    @Column(name = "disposition", nullable = false, length = 16)
    val disposition: String,

    @Column(name = "received_at", nullable = false)
    val receivedAt: LocalDateTime,
) : Persistable<String> {
    override fun getId(): String = notificationKey

    override fun isNew(): Boolean = true
}
