package top.foxball.shopmall.shared

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OrderIdempotency
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.repository.OrderIdempotencyRepository
import top.foxball.shopmall.service.CheckoutCurrency
import top.foxball.shopmall.service.PlaceOrderCommand
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

@Component
class OrderIdempotencyService(
    private val redis: StringRedisTemplate,
    private val properties: OrderProperties,
    private val repository: OrderIdempotencyRepository,
) {
    sealed interface Acquisition {
        data class Acquired internal constructor(
            internal val redisKey: String,
            internal val pendingValue: String,
            internal val requestHash: String,
        ) : Acquisition
        data class Pending(val requestHash: String? = null) : Acquisition
        data class Completed(val orderNo: String, val requestHash: String? = null) : Acquisition
        data class Rejected(val message: String, val requestHash: String? = null) : Acquisition
    }

    fun acquire(customerId: Long, clientKey: String, requestHash: String): Acquisition {
        val key = redisKey(customerId, clientKey)
        val pendingValue = "$HASHED_PENDING_PREFIX$requestHash:${UUID.randomUUID()}"
        val value = redis.execute(
            acquireScript,
            listOf(key),
            pendingValue,
            properties.idempotencyTtlSeconds.toString(),
        ) ?: PENDING
        return when {
            value == ACQUIRED -> Acquisition.Acquired(key, pendingValue, requestHash)
            value.startsWith(HASHED_PENDING_PREFIX) ->
                Acquisition.Pending(value.removePrefix(HASHED_PENDING_PREFIX).substringBefore(':'))
            value.startsWith(HASHED_COMPLETED_PREFIX) -> {
                val parts = value.removePrefix(HASHED_COMPLETED_PREFIX).split(':', limit = 2)
                if (parts.size == 2) Acquisition.Completed(parts[1], parts[0]) else Acquisition.Pending()
            }
            value.startsWith(HASHED_REJECTED_PREFIX) -> {
                val parts = value.removePrefix(HASHED_REJECTED_PREFIX).split(':', limit = 2)
                if (parts.size == 2) Acquisition.Rejected(parts[1], parts[0]) else Acquisition.Pending()
            }
            value.startsWith(COMPLETED_PREFIX) -> Acquisition.Completed(value.removePrefix(COMPLETED_PREFIX))
            value.startsWith(REJECTED_PREFIX) -> Acquisition.Rejected(value.removePrefix(REJECTED_PREFIX))
            else -> Acquisition.Pending()
        }
    }

    fun complete(lease: Acquisition.Acquired, orderNo: String): Boolean =
        finish(lease, "$HASHED_COMPLETED_PREFIX${lease.requestHash}:$orderNo")

    fun reject(lease: Acquisition.Acquired, message: String): Boolean =
        finish(lease, "$HASHED_REJECTED_PREFIX${lease.requestHash}:${message.take(300)}")

    private fun finish(lease: Acquisition.Acquired, value: String): Boolean =
        redis.execute(
            finishScript,
            listOf(lease.redisKey),
            lease.pendingValue,
            value,
            properties.idempotencyTtlSeconds.toString(),
        ) == 1L

    fun release(lease: Acquisition.Acquired) {
        redis.execute(releaseScript, listOf(lease.redisKey), lease.pendingValue)
    }

    fun replayOrderNo(
        customerId: Long,
        idempotencyKey: String,
        requestHash: String,
    ): String? {
        val existing = repository.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey)
            ?: return null
        if (existing.requestHash != requestHash) {
            throw IdempotencyConflictException()
        }
        return existing.orderNo
    }

    fun recordOrderNo(
        customerId: Long,
        idempotencyKey: String,
        requestHash: String,
        orderNo: String,
    ) {
        repository.saveAndFlush(
            OrderIdempotency(
                customerId = customerId,
                idempotencyKey = idempotencyKey,
                requestHash = requestHash,
                orderNo = orderNo,
            ),
        )
    }

    private fun redisKey(customerId: Long, clientKey: String): String =
        "order:idem:$customerId:${hash(clientKey.trim())}"

    companion object {
        internal fun requestHash(command: PlaceOrderCommand, currency: CheckoutCurrency): String = hash(buildString {
            if (currency != CheckoutCurrency.USD || command.quoteId != null) {
                append("checkout:v2|").append(currency.name).append('|')
                append(currency.paymentProvider).append('|').append(command.quoteId ?: "").append('|')
            }
            command.items.sortedWith(compareBy({ it.variantId }, { it.quantity })).forEach {
                append(it.variantId).append(':').append(it.quantity).append(';')
            }
            append('|').append(command.addressId)
            append('|').append(command.clientMessage.orEmpty())
        })

        private fun hash(value: String): String = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8)),
        )

        private const val ACQUIRED = "ACQUIRED"
        private const val PENDING = "PENDING"
        private const val COMPLETED_PREFIX = "COMPLETED:"
        private const val HASHED_PENDING_PREFIX = "PENDING_V2:"
        private const val HASHED_COMPLETED_PREFIX = "COMPLETED_V2:"
        private const val REJECTED_PREFIX = "REJECTED:"
        private const val HASHED_REJECTED_PREFIX = "REJECTED_V2:"

        private val acquireScript = DefaultRedisScript(
            """
                local current = redis.call('GET', KEYS[1])
                if current then return current end
                local inserted = redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2], 'NX')
                if inserted then return 'ACQUIRED' end
                return redis.call('GET', KEYS[1])
            """.trimIndent(),
            String::class.java,
        )

        private val finishScript = DefaultRedisScript(
            """
                if redis.call('GET', KEYS[1]) == ARGV[1] then
                    redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
                    return 1
                end
                return 0
            """.trimIndent(),
            Long::class.java,
        )

        private val releaseScript = DefaultRedisScript(
            """
                if redis.call('GET', KEYS[1]) == ARGV[1] then
                    return redis.call('DEL', KEYS[1])
                end
                return 0
            """.trimIndent(),
            Long::class.java,
        )
    }
}
