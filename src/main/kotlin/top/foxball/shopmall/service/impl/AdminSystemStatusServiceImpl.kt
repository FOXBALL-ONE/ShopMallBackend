package top.foxball.shopmall.service.impl

import io.micrometer.core.instrument.FunctionTimer
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Statistic
import io.micrometer.core.instrument.TimeGauge
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint
import org.springframework.boot.health.actuate.endpoint.IndicatedHealthDescriptor
import org.springframework.boot.micrometer.metrics.actuate.endpoint.MetricsEndpoint
import org.springframework.stereotype.Service
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminApplicationStatus
import top.foxball.shopmall.service.AdminDatabaseStatus
import top.foxball.shopmall.service.AdminHealthComponentStatus
import top.foxball.shopmall.service.AdminHttpStatus
import top.foxball.shopmall.service.AdminJvmStatus
import top.foxball.shopmall.service.AdminRedisStatus
import top.foxball.shopmall.service.AdminSystemResourcesStatus
import top.foxball.shopmall.service.AdminSystemStatus
import top.foxball.shopmall.service.AdminSystemStatusService
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Service
class AdminSystemStatusServiceImpl private constructor(
    private val adminAccessService: AdminAccessService,
    private val collectHealth: () -> HealthDescriptor?,
    private val meterRegistry: MeterRegistry,
    private val applicationName: String,
) : AdminSystemStatusService {
    @Autowired
    constructor(
        adminAccessService: AdminAccessService,
        healthSampler: AdminHealthStatusSampler,
        meterRegistry: MeterRegistry,
        @Value("\${spring.application.name:ShopMall}") applicationName: String,
    ) : this(adminAccessService, healthSampler::collect, meterRegistry, applicationName)

    internal constructor(
        adminAccessService: AdminAccessService,
        healthEndpoint: HealthEndpoint,
        meterRegistry: MeterRegistry,
        applicationName: String,
    ) : this(adminAccessService, healthEndpoint::health, meterRegistry, applicationName)

    private val logger = LoggerFactory.getLogger(javaClass)
    private val metricsEndpoint = MetricsEndpoint(meterRegistry)

    override fun getStatus(adminId: Long): AdminSystemStatus {
        adminAccessService.requireAdmin(adminId)
        val collectionStartedAt = System.nanoTime()

        val health = try {
            collectHealth()
        } catch (ex: Exception) {
            logger.warn("Unable to collect the application health summary", ex)
            null
        }
        val healthComponents = mutableListOf<AdminHealthComponentStatus>()
        if (health is CompositeHealthDescriptor) {
            health.components.orEmpty().forEach { (id, component) ->
                collectHealthComponents(id, component, healthComponents)
            }
        }

        val processStartTime = timeGaugeSeconds("process.start.time")
            ?.takeIf { it > 0 }
            ?.let { epochSeconds ->
                Instant.ofEpochMilli((epochSeconds * 1_000).roundToLong())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
            }
        val uptimeSeconds = nonNegativeLong(timeGaugeSeconds("process.uptime")) ?: 0

        val httpSamples = timerSamples("http.server.requests")
        val requestCount = httpSamples.sumOf { it.count ?: 0L }
        val serverErrorCount = httpSamples
            .filter { it.status?.toIntOrNull() in 500..599 && it.status?.length == 3 }
            .sumOf { it.count ?: 0L }
        val gcSamples = timerSamples("jvm.gc.pause", independent = true)
        val averageRequestMillis = if (requestCount > 0 && httpSamples.all { it.totalMillis != null }) {
            nonNegativeDouble(httpSamples.sumOf { it.totalMillis ?: 0.0 } / requestCount)
        } else {
            null
        }
        val maxRequestMillis = httpSamples.mapNotNull { it.maxMillis }.maxOrNull()

        val databaseStatus = healthComponents
            .firstOrNull { it.id == "db" || it.id.startsWith("db.") }
            ?.status
            ?: "UNKNOWN"
        val redisComponent = healthComponents
            .firstOrNull { it.id == "redis" || it.id.startsWith("redis.") }
        val redisStatus = redisComponent?.status ?: "UNKNOWN"
        val redisDetails = healthComponents
            .firstOrNull { (it.id == "redis" || it.id.startsWith("redis.")) && it.details.isNotEmpty() }
            ?.details
            ?: emptyMap()

        val application = AdminApplicationStatus(
            name = applicationName,
            version = javaClass.`package`?.implementationVersion ?: "development",
            startedAt = processStartTime,
            uptimeSeconds = uptimeSeconds,
        )
        val system = AdminSystemResourcesStatus(
            availableProcessors = nonNegativeInt(metricValue("system.cpu.count")) ?: 0,
            systemLoadAverage = nonNegativeDouble(metricValue("system.load.average.1m")),
            processCpuUsage = usageRatio(metricValue("process.cpu.usage")),
            systemCpuUsage = usageRatio(metricValue("system.cpu.usage")),
            diskTotalBytes = nonNegativeLong(metricValue("disk.total")),
            diskFreeBytes = nonNegativeLong(metricValue("disk.free")),
        )
        val jvm = AdminJvmStatus(
            heapUsedBytes = nonNegativeLong(metricValue("jvm.memory.used", tags = listOf("area:heap"))) ?: 0,
            heapCommittedBytes = nonNegativeLong(metricValue("jvm.memory.committed", tags = listOf("area:heap"))) ?: 0,
            heapMaxBytes = nonNegativeLong(metricValue("jvm.memory.max", tags = listOf("area:heap"))) ?: 0,
            nonHeapUsedBytes = nonNegativeLong(metricValue("jvm.memory.used", tags = listOf("area:nonheap"))) ?: 0,
            liveThreads = nonNegativeInt(metricValue("jvm.threads.live")) ?: 0,
            peakThreads = nonNegativeInt(metricValue("jvm.threads.peak")) ?: 0,
            daemonThreads = nonNegativeInt(metricValue("jvm.threads.daemon")) ?: 0,
            gcCollectionCount = gcSamples.mapNotNull { it.count }
                .takeIf { it.isNotEmpty() && it.size == gcSamples.size }
                ?.let { counts -> runCatching { counts.reduce { sum, count -> Math.addExact(sum, count) } }.getOrNull() },
            gcCollectionTimeMillis = gcSamples.mapNotNull { it.totalMillis }
                .takeIf { it.isNotEmpty() && it.size == gcSamples.size }
                ?.let { nonNegativeLong(it.sum()) },
        )
        val http = AdminHttpStatus(
            requestCount = requestCount,
            activeRequests = nonNegativeLong(
                metricValue("http.server.requests.active", Statistic.ACTIVE_TASKS)
                    ?: metricValue("http.server.requests.active"),
            ) ?: 0,
            serverErrorCount = serverErrorCount,
            averageDurationMillis = averageRequestMillis,
            maxDurationMillis = maxRequestMillis,
        )
        val database = AdminDatabaseStatus(
            status = databaseStatus,
            activeConnections = nonNegativeLong(metricValue("jdbc.connections.active")),
            idleConnections = nonNegativeLong(metricValue("jdbc.connections.idle")),
            minConnections = nonNegativeLong(metricValue("jdbc.connections.min")),
            maxConnections = nonNegativeLong(metricValue("jdbc.connections.max")),
        )

        return AdminSystemStatus(
            status = normalizedStatus(health?.status?.code),
            generatedAt = LocalDateTime.now(),
            collectionDurationMillis = ((System.nanoTime() - collectionStartedAt) / 1_000_000.0).roundToLong(),
            application = application,
            system = system,
            jvm = jvm,
            http = http,
            database = database,
            redis = AdminRedisStatus(
                status = redisStatus,
                version = redisDetails["version"],
                mode = redisDetails["mode"],
                role = redisDetails["role"],
                database = redisDetails.nonNegativeInt("database"),
                keyCount = redisDetails.nonNegativeLong("key_count"),
                expiringKeyCount = redisDetails.nonNegativeLong("expiring_key_count"),
                averageTtlMillis = redisDetails.nonNegativeLong("average_ttl_ms"),
                uptimeSeconds = redisDetails.nonNegativeLong("uptime_seconds"),
                usedMemoryBytes = redisDetails.nonNegativeLong("used_memory_bytes"),
                peakMemoryBytes = redisDetails.nonNegativeLong("peak_memory_bytes"),
                maxMemoryBytes = redisDetails.nonNegativeLong("max_memory_bytes"),
                connectedClients = redisDetails.nonNegativeLong("connected_clients"),
                maxClients = redisDetails.nonNegativeLong("max_clients"),
                blockedClients = redisDetails.nonNegativeLong("blocked_clients"),
                totalCommandsProcessed = redisDetails.nonNegativeLong("total_commands_processed"),
                operationsPerSecond = redisDetails.nonNegativeLong("operations_per_second"),
                keyspaceHits = redisDetails.nonNegativeLong("keyspace_hits"),
                keyspaceMisses = redisDetails.nonNegativeLong("keyspace_misses"),
                evictedKeys = redisDetails.nonNegativeLong("evicted_keys"),
            ),
            healthComponents = healthComponents.sortedBy { it.id },
        )
    }

    private fun timeGaugeSeconds(name: String): Double? = meterRegistry.find(name).gauges()
        .mapNotNull { gauge ->
            val value = runCatching {
                if (gauge is TimeGauge) gauge.value(TimeUnit.SECONDS) else gauge.value()
            }.getOrNull()
            nonNegativeDouble(value)
        }
        .takeIf { it.isNotEmpty() }
        ?.sum()

    private fun timerSamples(name: String, independent: Boolean = false): List<TimerSample> =
        meterRegistry.find(name).meters().mapNotNull { meter ->
            val status = meter.id.getTag("status")
            when (meter) {
                is Timer -> readTimer(status, meter::count, { meter.totalTime(TimeUnit.MILLISECONDS) }, independent) {
                    meter.max(TimeUnit.MILLISECONDS)
                }
                is FunctionTimer -> readTimer(
                    status,
                    { nonNegativeLong(meter.count()) },
                    { meter.totalTime(TimeUnit.MILLISECONDS) },
                    independent,
                )
                else -> null
            }
        }

    private fun readTimer(
        status: String?,
        readCount: () -> Long?,
        readTotalMillis: () -> Double,
        independent: Boolean,
        readMaxMillis: () -> Double? = { null },
    ): TimerSample {
        if (independent) {
            // GC totals are independent. Keep retrying a changing reading, while preserving
            // an unavailable field for the entire sample.
            var count = runCatching(readCount).getOrNull()?.takeIf { it >= 0 }
            var totalMillis = nonNegativeDouble(runCatching(readTotalMillis).getOrNull())
            repeat(3) {
                val confirmedCount = count?.let { runCatching(readCount).getOrNull()?.takeIf { it >= 0 } }
                val confirmedTotal = totalMillis?.let { nonNegativeDouble(runCatching(readTotalMillis).getOrNull()) }
                if (confirmedCount == count && confirmedTotal == totalMillis) {
                    return TimerSample(count, totalMillis, null, status)
                }
                count = confirmedCount
                totalMillis = confirmedTotal
            }
            return TimerSample(count, totalMillis, null, status)
        }
        // Micrometer exposes these as separate reads, including in Timer.takeSnapshot(). Validate
        // both cumulative counters around the maximum and bound retries when the meter stays busy.
        var count = runCatching(readCount).getOrNull()?.takeIf { it >= 0 }
            ?: return TimerSample(null, null, null, status)
        for (attempt in 1..3) {
            val totalMillis = nonNegativeDouble(runCatching(readTotalMillis).getOrNull())
            val maxMillis = nonNegativeDouble(runCatching(readMaxMillis).getOrNull())
            val confirmedTotal = nonNegativeDouble(runCatching(readTotalMillis).getOrNull())
            val confirmedCount = runCatching(readCount).getOrNull()?.takeIf { it >= 0 } ?: break
            if (count == confirmedCount && totalMillis != null && totalMillis == confirmedTotal &&
                (count > 0 || totalMillis == 0.0)
            ) {
                return TimerSample(count, totalMillis, maxMillis, status)
            }
            count = confirmedCount
        }
        return TimerSample(count, null, null, status)
    }

    private data class TimerSample(
        val count: Long?,
        val totalMillis: Double?,
        val maxMillis: Double?,
        val status: String?,
    )

    private fun collectHealthComponents(
        id: String,
        descriptor: HealthDescriptor,
        target: MutableList<AdminHealthComponentStatus>,
    ) {
        val details = if (descriptor is IndicatedHealthDescriptor) {
            descriptor.details.orEmpty().mapValues { (_, value) -> stringifyHealthDetail(value) }
        } else {
            emptyMap()
        }
        target += AdminHealthComponentStatus(
            id = id,
            status = normalizedStatus(descriptor.status.code),
            details = details,
        )
        if (descriptor is CompositeHealthDescriptor) {
            descriptor.components.orEmpty().forEach { (childId, child) ->
                collectHealthComponents("$id.$childId", child, target)
            }
        }
    }

    private fun metricDescriptor(
        name: String,
        tags: List<String> = emptyList(),
    ): MetricsEndpoint.MetricDescriptor? = runCatching { metricsEndpoint.metric(name, tags) }.getOrNull()

    private fun metricValue(
        name: String,
        statistic: Statistic = Statistic.VALUE,
        tags: List<String> = emptyList(),
    ): Double? = sample(metricDescriptor(name, tags), statistic)

    private fun sample(
        descriptor: MetricsEndpoint.MetricDescriptor?,
        statistic: Statistic,
    ): Double? = descriptor
        ?.measurements
        ?.firstOrNull { it.statistic == statistic }
        ?.value
        ?.takeIf { it.isFinite() }

    private fun nonNegativeDouble(value: Double?): Double? = value?.takeIf { it.isFinite() && it >= 0 }

    private fun usageRatio(value: Double?): Double? = nonNegativeDouble(value)?.coerceAtMost(1.0)

    private fun nonNegativeLong(value: Double?): Long? = nonNegativeDouble(value)?.roundToLong()

    private fun nonNegativeInt(value: Double?): Int? = nonNegativeDouble(value)?.roundToInt()

    private fun Map<String, String>.nonNegativeLong(name: String): Long? =
        this[name]?.toLongOrNull()?.takeIf { it >= 0 }

    private fun Map<String, String>.nonNegativeInt(name: String): Int? =
        this[name]?.toIntOrNull()?.takeIf { it >= 0 }

    private fun stringifyHealthDetail(value: Any?): String = when (value) {
        null -> "--"
        is Map<*, *> -> value.entries.joinToString(", ") { (key, item) -> "$key: ${stringifyHealthDetail(item)}" }
        is Iterable<*> -> value.joinToString(", ") { item -> stringifyHealthDetail(item) }
        is Array<*> -> value.joinToString(", ") { item -> stringifyHealthDetail(item) }
        else -> value.toString()
    }

    private fun normalizedStatus(status: String?): String = status?.trim()?.uppercase()?.ifEmpty { "UNKNOWN" } ?: "UNKNOWN"
}
