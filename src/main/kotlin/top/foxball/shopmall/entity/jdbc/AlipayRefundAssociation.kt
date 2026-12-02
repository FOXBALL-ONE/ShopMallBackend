package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
@Table(name = "alipay_refund_associations", uniqueConstraints = [UniqueConstraint(
    name = "uk_alipay_order_trade_refund", columnNames = ["order_id", "trade_no", "refund_no"],
)])
class AlipayRefundAssociation(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @Column(name = "order_id", nullable = false) val orderId: Long,
    @Column(name = "trade_no", nullable = false, length = 64) val tradeNo: String,
    @Column(name = "refund_no", nullable = false, length = 64) val refundNo: String,
    @Column(nullable = false) val observedAt: LocalDateTime,
)
