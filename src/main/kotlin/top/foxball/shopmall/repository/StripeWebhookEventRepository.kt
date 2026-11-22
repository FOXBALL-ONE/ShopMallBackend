package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.StripeWebhookEvent
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Lock

interface StripeWebhookEventRepository : JpaRepository<StripeWebhookEvent, String> {
    fun existsByPaymentIntentIdAndEventTypeInAndProcessedAtIsNull(
        paymentIntentId: String,
        eventTypes: Set<String>,
    ): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from StripeWebhookEvent e where e.eventId = :eventId")
    fun lockByEventId(@Param("eventId") eventId: String): StripeWebhookEvent?

    @Modifying
    @Query(
        value = """
            insert into stripe_webhook_events(event_id, event_type, received_at)
            values (:eventId, :eventType, current_timestamp)
            on conflict (event_id) do nothing
        """,
        nativeQuery = true,
    )
    fun claim(
        @Param("eventId") eventId: String,
        @Param("eventType") eventType: String,
    ): Int
}
