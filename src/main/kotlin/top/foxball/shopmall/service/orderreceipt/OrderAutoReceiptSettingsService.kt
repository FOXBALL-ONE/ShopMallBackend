package top.foxball.shopmall.service.orderreceipt

import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.service.AdminAccessService
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** UTC creation-time boundary and the receipt period for orders created from that boundary. */
data class OrderAutoReceiptPolicy(val effectiveFrom: LocalDateTime, val autoReceiptDays: Int)

class OrderAutoReceiptSettingsUnavailableException(cause: RuntimeException? = null) :
    BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取或保存自动收货设置") {
    init {
        initCause(cause)
    }
}

internal data class OrderAutoReceiptSettings(
    val settingsId: String,
    val version: Long,
    val policy: OrderAutoReceiptPolicy,
    val updatedBy: Long?,
)

@Service
class OrderAutoReceiptSettingsService(
    private val redis: StringRedisTemplate,
    private val adminAccessService: AdminAccessService,
) {
    /** The scheduler must skip its run when the authoritative history is unavailable. */
    fun loadPolicies(): List<OrderAutoReceiptPolicy> = loadHistory().entries.map { it.policy }

    internal fun getSettings(adminId: Long): OrderAutoReceiptSettings {
        adminAccessService.requireAdmin(adminId)
        return loadHistory().current
    }

    internal fun updateSettings(
        adminId: Long,
        autoReceiptDays: Int,
        expectedSettingsId: String,
        expectedVersion: Long,
    ): OrderAutoReceiptSettings {
        adminAccessService.requireAdmin(adminId)
        if (autoReceiptDays !in DAYS_RANGE) {
            throw ParamErrorException("auto_receipt_days 必须是 1 至 365 的整数")
        }
        if (expectedSettingsId.isBlank() || expectedVersion < 0) {
            throw ParamErrorException("expected_settings_id 不能为空，expected_version 必须是非负整数")
        }

        val stored = execute("inspect")
        if (stored.isEmpty()) throw OrderAutoReceiptSettingsConflictException()
        val history = decodeHistory(stored)
        if (history.current.settingsId != expectedSettingsId || history.current.version != expectedVersion) {
            throw OrderAutoReceiptSettingsConflictException()
        }
        val updated = execute("append", stored, autoReceiptDays.toString(), adminId.toString())
        if (updated.isEmpty()) throw OrderAutoReceiptSettingsConflictException()
        return decodeHistory(updated).current
    }

    private fun loadHistory(): PolicyHistory =
        decodeHistory(execute("load", UUID.randomUUID().toString(), DEFAULT_DAYS.toString()))

    private fun execute(vararg arguments: String): String = try {
        checkNotNull(redis.execute(storageScript, listOf(HISTORY_KEY, CHECKSUM_KEY), *arguments))
    } catch (exception: RuntimeException) {
        throw OrderAutoReceiptSettingsUnavailableException(exception)
    }

    // The header is the generation. Each appended row is one version in chronological order.
    // Redis TIME supplies seconds and microseconds. The final two fields record the audit trail.
    private fun decodeHistory(stored: String): PolicyHistory = try {
        val lines = stored.split('\n')
        val settingsId = lines.first()
        check(UUID.fromString(settingsId).toString() == settingsId)
        check(lines.size >= 2)
        val entries = ArrayList<OrderAutoReceiptSettings>(lines.size - 1)
        for (index in 1 until lines.size) {
            val fields = lines[index].split('|')
            check(fields.size == 5)
            val (seconds, micros, days, before, operator) = fields
            val microseconds = micros.toInt()
            check(microseconds in 0..999_999)
            val effectiveFrom = LocalDateTime.ofEpochSecond(seconds.toLong(), microseconds * 1_000, ZoneOffset.UTC)
            val receiptDays = days.toInt()
            check(receiptDays in DAYS_RANGE)
            val previous = entries.lastOrNull()
            val updatedBy = if (previous == null) {
                check(receiptDays == DEFAULT_DAYS && before.isEmpty() && operator.isEmpty())
                null
            } else {
                check(effectiveFrom.isAfter(previous.policy.effectiveFrom) && before.toInt() == previous.policy.autoReceiptDays)
                operator.toLong().also { check(it > 0) }
            }
            entries.add(
                OrderAutoReceiptSettings(
                    settingsId,
                    index.toLong(),
                    OrderAutoReceiptPolicy(effectiveFrom, receiptDays),
                    updatedBy,
                ),
            )
        }
        PolicyHistory(entries)
    } catch (exception: RuntimeException) {
        throw OrderAutoReceiptSettingsUnavailableException(exception)
    }

    private data class PolicyHistory(val entries: List<OrderAutoReceiptSettings>) {
        val current: OrderAutoReceiptSettings get() = entries.last()
    }

    internal companion object {
        const val HISTORY_KEY = "shopmall:{order-auto-receipt}:history"
        const val CHECKSUM_KEY = "shopmall:{order-auto-receipt}:checksum"
        private const val DEFAULT_DAYS = 30
        private val DAYS_RANGE = 1..365
        private val storageScript = DefaultRedisScript<String>().apply {
            setLocation(ClassPathResource("META-INF/scripts/order_auto_receipt_policy.lua"))
            resultType = String::class.java
        }
    }
}

internal class OrderAutoReceiptSettingsConflictException :
    BusinessException(HttpStatus.CONFLICT, "自动收货设置已变更，请重新加载后再保存")
