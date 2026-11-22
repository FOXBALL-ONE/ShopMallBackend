package top.foxball.shopmall.service

import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import java.time.LocalDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

/** 首页公共推荐的进程内短期响应缓存；缓存内容为不可变快照，不持有 JPA 实体。 */
@Component
class HomeRecommendationCache {
    private data class RequestKey(
        val channel: HomeRecommendationPlan.Channel,
        val sectionLimit: Int,
        val productLimitPerGroup: Int?,
    )

    private class Load(
        val generation: Long,
        val result: CompletableFuture<HomeRecommendationService.ResolvedPlan?> = CompletableFuture(),
    )

    private val monitor = Any()
    private var generation = 0L
    private val currentResponses = mutableMapOf<RequestKey, HomeRecommendationService.ResolvedPlan>()
    private val lastSuccessfulResponses = mutableMapOf<RequestKey, HomeRecommendationService.ResolvedPlan>()
    private val loads = mutableMapOf<RequestKey, Load>()

    fun getCurrent(
        channel: HomeRecommendationPlan.Channel,
        sectionLimit: Int,
        productLimitPerGroup: Int?,
        currentTime: LocalDateTime,
    ): HomeRecommendationService.ResolvedPlan? = synchronized(monitor) {
        val requestKey = RequestKey(channel, sectionLimit, productLimitPerGroup)
        val entry = currentResponses[requestKey] ?: return null
        if (entry.expiresAt <= currentTime) {
            currentResponses.remove(requestKey)
            return null
        }
        entry
    }

    /** 每个请求参数和代次仅执行一次加载；失效会唤醒等待者，旧加载只能重试，不能重新发布旧快照。 */
    fun getOrLoadCurrent(
        channel: HomeRecommendationPlan.Channel,
        sectionLimit: Int,
        productLimitPerGroup: Int?,
        now: () -> LocalDateTime,
        loader: () -> HomeRecommendationService.ResolvedPlan,
    ): HomeRecommendationService.ResolvedPlan {
        val key = RequestKey(channel, sectionLimit, productLimitPerGroup)
        while (true) {
            var owner = false
            val load = synchronized(monitor) {
                getCurrent(channel, sectionLimit, productLimitPerGroup, now())?.let { return it }
                loads.getOrPut(key) {
                    owner = true
                    Load(generation)
                }
            }
            if (owner) {
                try {
                    val value = loader()
                    synchronized(monitor) {
                        if (generation == load.generation && loads[key] === load) {
                            if (value.expiresAt > now()) {
                                currentResponses[key] = value
                                if (!value.degraded) lastSuccessfulResponses[key] = value
                            }
                            loads.remove(key)
                            load.result.complete(value)
                        } else {
                            load.result.complete(null)
                        }
                    }
                } catch (error: Throwable) {
                    synchronized(monitor) {
                        if (generation == load.generation && loads[key] === load) {
                            loads.remove(key)
                            load.result.completeExceptionally(error)
                        } else {
                            load.result.complete(null)
                        }
                    }
                    if (error is Error) throw error
                }
            }
            val value = try {
                load.result.join()
            } catch (error: CompletionException) {
                throw error.cause ?: error
            }
            synchronized(monitor) {
                if (generation == load.generation && value != null) return value
            }
        }
    }

    fun getLastSuccessful(
        channel: HomeRecommendationPlan.Channel,
        sectionLimit: Int,
        productLimitPerGroup: Int?,
    ): HomeRecommendationService.ResolvedPlan? = synchronized(monitor) {
        lastSuccessfulResponses[RequestKey(channel, sectionLimit, productLimitPerGroup)]
    }

    fun invalidateAll() = synchronized(monitor) {
        generation++
        currentResponses.clear()
        lastSuccessfulResponses.clear()
        loads.values.forEach { it.result.complete(null) }
        loads.clear()
    }

    fun invalidateAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit() {
                        invalidateAll()
                    }
                },
            )
        } else {
            invalidateAll()
        }
    }
}
