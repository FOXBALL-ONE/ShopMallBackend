package top.foxball.shopmall.entity.jdbc

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.hibernate.annotations.CreationTimestamp
import java.time.LocalDateTime

/** 人工调账流水；保留标识快照，SKU 删除后仍保留审计记录。 */
@Entity
@Table(
    name = "product_stock_adjustments",
    indexes = [Index(name = "idx_stock_adjustments_variant_created", columnList = "variant_id, created_at, id")],
)
class ProductStockAdjustment(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @field:Min(1)
    @Column(name = "variant_id", nullable = false, updatable = false)
    var variantId: Long = 0,

    @field:Min(1)
    @Column(name = "operator_id", nullable = false, updatable = false)
    var operatorId: Long = 0,

    @field:NotBlank
    @field:Size(max = 500)
    @Column(nullable = false, updatable = false, length = 500)
    var reason: String = "",

    @Column(nullable = false, updatable = false)
    var adjustment: Int = 0,

    @field:Min(0)
    @Column(name = "stock_before", nullable = false, updatable = false)
    var stockBefore: Int = 0,

    @field:Min(0)
    @Column(name = "stock_after", nullable = false, updatable = false)
    var stockAfter: Int = 0,

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: LocalDateTime? = null,
)
