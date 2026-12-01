package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.connection.RedisStreamCommands
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.service.OutboxMailReview
import top.foxball.shopmall.service.PaymentRefundNoticeCodec
import java.time.Clock
import java.time.Duration

@Component
class OutboxRelayScheduler(
    private val repository: OutboxEventRepository,
    private val redis: StringRedisTemplate,
    private val properties: OrderProperties,
    private val clock: Clock,
) {
    @Transactional
    @Scheduled(fixedDelayString = "\${shopmall.order.outbox-relay-delay-ms:5000}")
    fun relay() {
        val now = clock.instant()
        val sentBefore = now.minusSeconds(properties.outboxAckSlaSeconds)
        repository.lockRelayBatch(now, sentBefore).forEach { event ->
            if (OutboxMailReview.isMail(event.aggregateType, event.eventType)) {
                val marker = event.lastErrorCode
                val reviewCode = when {
                    marker == PaymentRefundNoticeCodec.HISTORICAL_DELIVERY_UNVERIFIED_ERROR_CODE -> marker
                    marker?.startsWith(OutboxMailReview.ATTEMPT_PREFIX) == true ->
                        OutboxMailReview.UNCERTAIN_PREFIX + marker.removePrefix(OutboxMailReview.ATTEMPT_PREFIX)
                    marker?.startsWith(OutboxDeliveryMarkers.LEASE_PREFIX) == true ||
                        OutboxMailReview.uncertain(OutboxDeliveryMarkers.publicErrorCode(marker)) ->
                        OutboxMailReview.UNCERTAIN_ERROR
                    else -> null
                }
                if (reviewCode != null) {
                    event.parkMail(reviewCode)
                    return@forEach
                }
                if (event.status == OutboxEvent.Status.SENT &&
                    marker != null && marker.startsWith(OutboxMailReview.PREPARATION_PREFIX)
                ) {
                    event.attempts += 1
                    if (event.attempts >= properties.outboxMaxAttempts) {
                        event.parkMail(OutboxMailReview.PREPARATION_ERROR)
                    } else {
                        val recordId = marker.removePrefix(OutboxMailReview.PREPARATION_PREFIX)
                        event.status = OutboxEvent.Status.PENDING
                        event.lastErrorCode = "${OutboxDeliveryMarkers.RETRY_PREFIX}$recordId:${OutboxMailReview.PREPARATION_ERROR}"
                        event.nextAttemptAt = now.plusSeconds((1L shl event.attempts.coerceIn(0, 8)).coerceAtMost(300))
                    }
                    return@forEach
                }
            }
            try {
                val eventId = requireNotNull(event.id)
                val recordId = redis.opsForStream<String, String>().add(
                    MapRecord.create(
                        STREAM,
                        mapOf(
                            "outboxId" to eventId.toString(),
                            "aggregateType" to event.aggregateType,
                            "aggregateId" to event.aggregateId.toString(),
                            "eventType" to event.eventType,
                            "payload" to event.payload,
                        ),
                    ),
                    RedisStreamCommands.XAddOptions.maxlen(properties.streamMaxLen)
                        .approximateTrimming(true),
                )
                checkNotNull(recordId) { "OUTBOX_RELAY_NO_RECORD" }
                event.status = OutboxEvent.Status.SENT
                event.nextAttemptAt = now
                event.lastErrorCode = "${OutboxDeliveryMarkers.SENT_PREFIX}${recordId.value}"
            } catch (ex: Exception) {
                event.attempts += 1
                event.status = if (event.attempts >= properties.outboxMaxAttempts) {
                    OutboxEvent.Status.DEAD
                } else {
                    OutboxEvent.Status.PENDING
                }
                event.nextAttemptAt = now.plusSeconds(
                    (1L shl event.attempts.coerceIn(0, 8)).coerceAtMost(300),
                )
                event.lastErrorCode = when (ex) {
                    is RedisConnectionFailureException -> "OUTBOX_RELAY_UNAVAILABLE"
                    is QueryTimeoutException -> "OUTBOX_RELAY_TIMEOUT"
                    else -> "OUTBOX_RELAY_FAILED"
                }
                logger.error("Failed to relay outbox event {} code={}", event.id, event.lastErrorCode)
            }
        }
    }

    @Transactional
    @Scheduled(cron = "0 15 3 * * *")
    fun cleanAcknowledged() {
        repository.deleteAcknowledgedBefore(
            OutboxEvent.Status.ACKNOWLEDGED,
            clock.instant().minus(Duration.ofDays(properties.outboxRetentionDays)),
        )
    }

    private companion object {
        const val STREAM = "order:events"
        val logger = LoggerFactory.getLogger(OutboxRelayScheduler::class.java)
    }
}
