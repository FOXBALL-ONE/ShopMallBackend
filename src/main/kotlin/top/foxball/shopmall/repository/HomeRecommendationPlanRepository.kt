package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import java.time.LocalDateTime
import java.util.concurrent.locks.ReentrantLock

interface HomeRecommendationPlanRepository :
    JpaRepository<HomeRecommendationPlan, Long>,
    JpaSpecificationExecutor<HomeRecommendationPlan>,
    HomeRecommendationChannelLock {

    @Query(
        "select p from HomeRecommendationPlan p where p.channel = :channel and p.status = :status " +
            "and p.effectiveFrom <= :now and (p.effectiveUntil is null or p.effectiveUntil > :now) " +
            "order by p.effectiveFrom desc, p.publishedAt desc, p.id desc",
    )
    fun findCurrent(
        @Param("channel") channel: HomeRecommendationPlan.Channel,
        @Param("status") status: HomeRecommendationPlan.Status,
        @Param("now") now: LocalDateTime,
        pageable: Pageable,
    ): List<HomeRecommendationPlan>

    // 先按状态各选一条，保留排期复验失败时可以使用的已发布方案。
    @Query(
        value = """
            select p.* from home_recommendation_plans p
            join (
                select id, row_number() over (
                    partition by status order by effective_from desc, published_at desc nulls last, id desc
                ) as status_rank
                from home_recommendation_plans
                where channel = :channel and status in ('PUBLISHED', 'SCHEDULED')
                    and effective_from <= :now and (effective_until is null or effective_until > :now)
            ) ranked on ranked.id = p.id and ranked.status_rank = 1
        """,
        nativeQuery = true,
    )
    fun findCurrentCandidates(
        @Param("channel") channel: String,
        @Param("now") now: LocalDateTime,
    ): List<HomeRecommendationPlan>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from HomeRecommendationPlan p where p.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): HomeRecommendationPlan?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        "select p from HomeRecommendationPlan p where p.channel = :channel and p.status in :statuses " +
            "order by p.effectiveFrom asc, p.id asc",
    )
    fun findActiveForUpdate(
        @Param("channel") channel: HomeRecommendationPlan.Channel,
        @Param("statuses") statuses: Collection<HomeRecommendationPlan.Status>,
    ): List<HomeRecommendationPlan>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        "select p from HomeRecommendationPlan p where p.status in :statuses and p.effectiveUntil is not null " +
            "and p.effectiveUntil <= :now order by p.effectiveUntil asc, p.id asc",
    )
    fun findDueForExpiration(
        @Param("statuses") statuses: Collection<HomeRecommendationPlan.Status>,
        @Param("now") now: LocalDateTime,
    ): List<HomeRecommendationPlan>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        "select p from HomeRecommendationPlan p where p.status = :status and p.effectiveFrom <= :now " +
            "and (p.effectiveUntil is null or p.effectiveUntil > :now) " +
            "order by p.channel asc, p.effectiveFrom desc, p.id desc",
    )
    fun findDueForPublication(
        @Param("status") status: HomeRecommendationPlan.Status,
        @Param("now") now: LocalDateTime,
    ): List<HomeRecommendationPlan>
}

interface HomeRecommendationChannelLock {
    fun lockChannel(channel: HomeRecommendationPlan.Channel)
}

class HomeRecommendationChannelLockImpl(private val jdbcTemplate: JdbcTemplate) : HomeRecommendationChannelLock {
    override fun lockChannel(channel: HomeRecommendationPlan.Channel) {
        check(TransactionSynchronizationManager.isActualTransactionActive())
        val database = jdbcTemplate.execute(ConnectionCallback { connection ->
            val product = connection.metaData.databaseProductName
            if (product == "PostgreSQL") {
                connection.prepareStatement("select pg_advisory_xact_lock(hashtextextended(?, 0))").use {
                    it.setString(1, "home-recommendation:${channel.name}")
                    it.execute()
                }
            }
            product
        })
        if (database == "PostgreSQL") return
        check(database == "H2")
        // Match the transaction lifetime of the PostgreSQL lock in the embedded test database.
        val lock = embeddedLocks.getValue(channel)
        lock.lock()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) = lock.unlock()
        })
    }

    private companion object {
        val embeddedLocks = HomeRecommendationPlan.Channel.entries.associateWith { ReentrantLock() }
    }
}
