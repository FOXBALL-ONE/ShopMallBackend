package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

@Entity
@Table(name = "settlement_batches", indexes = [Index(columnList = "provider,business_day")])
class SettlementBatch(
    // 完整摘要包含渠道、账日及双边流水；主键同时是跨实例导入幂等约束。
    @Id @Column(length = 64) val id: String,
    @Column(nullable = false, length = 8) val provider: String,
    @Column(name = "business_day", nullable = false) val businessDay: LocalDate,
    val importedBy: Long,
    val importedAt: LocalDateTime,
    val transactionCount: Int,
    var differenceCount: Int,
    @Column(nullable = false, columnDefinition = "text") val currencyTotals: String,
)

@Entity
@Table(name = "settlement_lines", uniqueConstraints = [UniqueConstraint(
    name = "uk_settlement_line_reference", columnNames = ["batch_id", "kind", "payment_ref", "refund_ref"],
)], indexes = [Index(columnList = "batch_id,resolved_at")])
class SettlementLine(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) var id: Long? = null,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "batch_id") val batch: SettlementBatch,
    @Column(nullable = false, length = 8) val kind: String,
    @Column(name = "payment_ref", nullable = false) val paymentRef: String,
    @Column(name = "refund_ref", nullable = false) val refundRef: String,
    val orderNo: String?,
    @Column(length = 3) val localCurrency: String?,
    @Column(precision = 16, scale = 2) val localGross: BigDecimal?,
    @Column(length = 3) val channelCurrency: String?,
    @Column(precision = 16, scale = 2) val channelGross: BigDecimal?,
    @Column(precision = 16, scale = 2) val channelFee: BigDecimal?,
    @Column(precision = 16, scale = 2) val channelNet: BigDecimal?,
    @Column(nullable = false) val difference: String,
    var resolvedBy: Long? = null,
    @Column(name = "resolved_at") var resolvedAt: LocalDateTime? = null,
    @Column(length = 300) var resolution: String? = null,
)
