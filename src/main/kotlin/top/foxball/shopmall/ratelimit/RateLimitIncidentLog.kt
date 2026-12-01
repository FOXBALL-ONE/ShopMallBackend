package top.foxball.shopmall.ratelimit

import org.slf4j.Logger
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/** Aggregates recurring failures for one operation and failure category on this node. */
internal class RateLimitIncidentLog(
    private val log: Logger,
    private val failure: String,
    private val recovery: String,
) {
    private val lastFailureLoggedAt = AtomicLong(NO_ACTIVE_INCIDENT)

    fun recordFailure(cause: Throwable? = null) {
        val previous = lastFailureLoggedAt.get()
        val now = System.nanoTime()
        if (previous != NO_ACTIVE_INCIDENT && now - previous < FAILURE_LOG_INTERVAL_NANOS) return
        val timestamp = if (now == NO_ACTIVE_INCIDENT) now + 1 else now
        if (lastFailureLoggedAt.compareAndSet(previous, timestamp)) {
            log.error(failure, cause)
        }
    }

    fun recordSuccess() {
        val previous = lastFailureLoggedAt.get()
        if (previous != NO_ACTIVE_INCIDENT && lastFailureLoggedAt.compareAndSet(previous, NO_ACTIVE_INCIDENT)) {
            log.info(recovery)
        }
    }

    private companion object {
        const val NO_ACTIVE_INCIDENT = Long.MIN_VALUE
        val FAILURE_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos()
    }
}
