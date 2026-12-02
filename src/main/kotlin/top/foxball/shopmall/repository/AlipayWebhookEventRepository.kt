package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.JpaRepository
import top.foxball.shopmall.entity.jdbc.AlipayWebhookEvent

interface AlipayWebhookEventRepository : JpaRepository<AlipayWebhookEvent, String> {
    fun existsByOrderNoAndDisposition(orderNo: String, disposition: String): Boolean
}
