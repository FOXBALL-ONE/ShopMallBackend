package top.foxball.shopmall.repository

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import top.foxball.shopmall.entity.jdbc.ProductStockAdjustment

interface ProductStockAdjustmentRepository : JpaRepository<ProductStockAdjustment, Long> {
    fun findAllByVariantIdOrderByCreatedAtDescIdDesc(variantId: Long, pageable: Pageable): Page<ProductStockAdjustment>
}
