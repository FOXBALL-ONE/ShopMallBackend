package top.foxball.shopmall.repository

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import top.foxball.shopmall.entity.jdbc.PaymentTaskReplayAudit

interface PaymentTaskReplayAuditRepository : JpaRepository<PaymentTaskReplayAudit, Long> {
    fun findByTaskIdOrderByReplayedAtDescIdDesc(taskId: Long, pageable: Pageable): Page<PaymentTaskReplayAudit>
}
