package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.JpaRepository
import top.foxball.shopmall.entity.jdbc.AlipayRefundAssociation

interface AlipayRefundAssociationRepository : JpaRepository<AlipayRefundAssociation, Long> {
    fun existsByOrderIdAndTradeNoAndRefundNo(orderId: Long, tradeNo: String, refundNo: String): Boolean
    fun findAllByOrderId(orderId: Long): List<AlipayRefundAssociation>
}
