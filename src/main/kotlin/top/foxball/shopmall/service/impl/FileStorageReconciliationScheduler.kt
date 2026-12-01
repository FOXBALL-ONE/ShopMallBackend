package top.foxball.shopmall.service.impl

import org.springframework.beans.factory.ObjectProvider
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration

@Component
class FileStorageReconciliationScheduler(
    private val files: ObjectProvider<FileServiceImpl>,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock,
) {
    private val transactions = TransactionTemplate(transactionManager).apply { timeout = 10 }

    @Scheduled(fixedDelayString = "\${shopmall.file.reconcile-delay-ms:900000}")
    fun reconcile() {
        // Older deployments wrote directly to the final path without a transaction-lifetime file lock.
        val orphanCutoff = FileTime.from(clock.instant().minus(Duration.ofHours(1)))
        files.ifAvailable?.reconcileStorage(transactions, orphanCutoff)
    }
}
