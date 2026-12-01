package top.foxball.shopmall.service.impl

import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.service.OrderPaymentService
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime

/** 游标轮转保证长期处理中订单不会饿死后续订单；一次失败不停止其它订单恢复。 */
@Component
@ConditionalOnProperty(prefix = "shopmall.order", name = ["payment-reconciliation-enabled"], matchIfMissing = true)
class PaymentRecoveryScheduler(
    private val orders: OrderRepository,
    private val payments: OrderPaymentService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    registry: MeterRegistry,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val failures = registry.counter("shopmall.payment.reconciliation.failures")
    private val successes = registry.counter("shopmall.payment.reconciliation.successes")
    private var after = 0L
    private var collectedAfter = 0L

    @Scheduled(fixedDelayString = "\${shopmall.order.payment-reconciliation-delay-ms:60000}")
    fun reconcile() {
        val ids = orders.findPaymentRecoveryIds(after, PageRequest.of(0, 50))
        after = ids.lastOrNull() ?: 0L
        reconcileBatch(ids)
    }

    @Scheduled(fixedDelayString = "\${shopmall.order.collected-payment-reconciliation-delay-ms:60000}")
    fun reconcileRecentCollections() {
        val ids = orders.findRecentCollectedPaymentIds(
            collectedAfter, clock.instant().minus(Duration.ofDays(30)), PageRequest.of(0, 20),
        )
        collectedAfter = ids.lastOrNull() ?: 0L
        reconcileBatch(ids)
    }

    private fun reconcileBatch(ids: List<Long>) {
        ids.forEach { id ->
            try {
                payments.reconcilePayment(id)
                successes.increment()
            } catch (ex: Exception) {
                failures.increment()
                logger.warn("Payment reconciliation failed for order {}: {}", id, ex.javaClass.simpleName)
                try {
                    transactions.executeWithoutResult {
                        val order = orders.lockById(id) ?: return@executeWithoutResult
                        if (order.effectivePaymentProvider == "alipay" &&
                            (order.paymentStatus == OrderPaymentStatus.REFUND_FAILED ||
                                order.paymentReconcileError?.startsWith("ALIPAY_REFUND_") == true)
                        ) return@executeWithoutResult
                        order.paymentReconcileError = ex.javaClass.simpleName.take(128)
                        order.paymentReconciledAt = LocalDateTime.now(clock)
                    }
                } catch (recordingFailure: Exception) {
                    logger.warn(
                        "Could not record payment reconciliation failure for order {}: {}",
                        id,
                        recordingFailure.javaClass.simpleName,
                    )
                }
            }
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(PaymentRecoveryScheduler::class.java)
    }
}
