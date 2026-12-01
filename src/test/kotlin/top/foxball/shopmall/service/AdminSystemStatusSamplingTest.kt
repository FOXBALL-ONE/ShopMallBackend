package top.foxball.shopmall.service

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Measurement
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MockClock
import io.micrometer.core.instrument.Statistic
import io.micrometer.core.instrument.TimeGauge
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.core.instrument.distribution.pause.PauseDetector
import io.micrometer.core.instrument.simple.SimpleConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups
import org.springframework.boot.health.actuate.endpoint.StatusAggregator
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointProperties
import org.springframework.boot.health.contributor.CompositeHealthContributor
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthContributor
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.registry.DefaultHealthContributorRegistry
import org.springframework.boot.health.registry.DefaultReactiveHealthContributorRegistry
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.impl.AdminHealthStatusSampler
import top.foxball.shopmall.service.impl.AdminSystemStatusServiceImpl
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.function.DoubleSupplier
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminSystemStatusSamplingTest {
    private val registry = SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock())

    @AfterEach
    fun closeRegistry() {
        registry.close()
    }

    @Test
    fun `aggregates a failed data source with its healthy sibling and preserves other sections`() {
        registry.gaugeValue("jdbc.connections.active", 2.0)
        registry.gaugeValue("disk.total", 2048.0)
        registry.gaugeValue("disk.free", 512.0)
        val health = endpoint(
            "db" to CompositeHealthContributor.fromMap(
                mapOf(
                    "primary" to HealthIndicator { Health.up().build() },
                    "secondary" to HealthIndicator { Health.down().build() },
                ),
            ),
            "redis" to HealthIndicator {
                Health.up().withDetail("average_ttl_ms", 1450L).build()
            },
            "diskSpace" to HealthIndicator { Health.up().build() },
        )

        val result = service(health).getStatus(99L)

        assertEquals("DOWN", result.status)
        assertEquals("DOWN", result.database.status)
        assertEquals(2L, result.database.activeConnections)
        assertEquals("UP", result.redis.status)
        assertEquals(1450L, result.redis.averageTtlMillis)
        assertEquals(512L, result.system.diskFreeBytes)
        assertEquals(
            listOf("db", "db.primary", "db.secondary", "diskSpace", "redis"),
            result.healthComponents.map { it.id },
        )
        assertEquals("UP", result.healthComponents.single { it.id == "db.primary" }.status)
        assertEquals("DOWN", result.healthComponents.single { it.id == "db.secondary" }.status)
    }

    @Test
    fun `reports zero or null according to the current contract for absent meters`() {
        val result = service(endpoint("ping" to HealthIndicator { Health.up().build() })).getStatus(99L)

        assertEquals("UP", result.status)
        assertNull(result.application.startedAt)
        assertEquals(0L, result.application.uptimeSeconds)
        assertEquals(0, result.system.availableProcessors)
        assertNull(result.system.systemCpuUsage)
        assertNull(result.system.diskFreeBytes)
        assertEquals(0L, result.jvm.heapUsedBytes)
        assertEquals(0, result.jvm.liveThreads)
        assertNull(result.jvm.gcCollectionCount)
        assertNull(result.jvm.gcCollectionTimeMillis)
        assertEquals(0L, result.http.requestCount)
        assertEquals(0L, result.http.activeRequests)
        assertNull(result.http.averageDurationMillis)
        assertNull(result.http.maxDurationMillis)
        assertEquals("UNKNOWN", result.database.status)
        assertNull(result.database.maxConnections)
        assertEquals("UNKNOWN", result.redis.status)
        assertNull(result.redis.keyCount)
    }

    @Test
    fun `retains healthy metrics when a measurement throws or returns unusable values`() {
        Meter.builder(
            "disk.free",
            Meter.Type.GAUGE,
            listOf(Measurement(DoubleSupplier { error("simulated read failure") }, Statistic.VALUE)),
        ).register(registry)
        registry.gaugeValue("disk.total", 4096.0)
        registry.gaugeValue("system.load.average.1m", -1.0)
        registry.gaugeValue("process.cpu.usage", Double.NaN)
        registry.gaugeValue("system.cpu.usage", 0.35)

        val result = service(endpoint("ping" to HealthIndicator { Health.up().build() })).getStatus(99L)

        assertEquals("UP", result.status)
        assertEquals(4096L, result.system.diskTotalBytes)
        assertNull(result.system.diskFreeBytes)
        assertNull(result.system.systemLoadAverage)
        assertNull(result.system.processCpuUsage)
        assertEquals(0.35, result.system.systemCpuUsage)
    }

    @Test
    fun `total requests and 5xx requests cannot describe different samples in one response`() {
        val changingRegistry = object : SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock()) {
            override fun newTimer(
                id: Meter.Id,
                distributionStatisticConfig: DistributionStatisticConfig,
                pauseDetector: PauseDetector,
            ): Timer {
                val timer = super.newTimer(id, distributionStatisticConfig, pauseDetector)
                if (id.getTag("status") != "503") return timer
                return object : Timer by timer {
                    private val sampledCount = AtomicLong(1)

                    override fun count() = sampledCount.getAndSet(3)

                    override fun measure(): Iterable<Measurement> = timer.measure().map { measurement ->
                        if (measurement.statistic == Statistic.COUNT) {
                            Measurement(DoubleSupplier { count().toDouble() }, Statistic.COUNT)
                        } else {
                            measurement
                        }
                    }
                }
            }
        }
        try {
            changingRegistry.timer("http.server.requests", "status", "503").record(Duration.ofMillis(100))

            val http = service(endpoint("ping" to HealthIndicator { Health.up().build() }), changingRegistry)
                .getStatus(99L).http

            assertEquals(3L, http.requestCount)
            assertEquals(http.requestCount, http.serverErrorCount, "Every recorded request is a 503")
        } finally {
            changingRegistry.close()
        }
    }

    @Test
    fun `keeps cumulative HTTP average after the recent maximum expires`() {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        try {
            val timer = Timer.builder("http.server.requests")
                .tag("status", "200")
                .distributionStatisticExpiry(Duration.ofSeconds(1))
                .distributionStatisticBufferLength(2)
                .register(meters)
            val sampler = endpoint("ping" to HealthIndicator { Health.up().build() })
            timer.record(Duration.ofMillis(800))

            assertEquals(800.0, service(sampler, meters).getStatus(99L).http.averageDurationMillis)
            clock.add(Duration.ofSeconds(3))
            timer.record(Duration.ofMillis(100))

            val http = service(sampler, meters).getStatus(99L).http

            assertEquals(2L, http.requestCount)
            assertEquals(100.0, http.maxDurationMillis)
            assertEquals(450.0, http.averageDurationMillis)
        } finally {
            meters.close()
        }
    }

    @Test
    fun `retries HTTP and GC sampling when a recording completes between count and total`() {
        val changingRegistry = object : SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock()) {
            override fun newTimer(id: Meter.Id, config: DistributionStatisticConfig, pauseDetector: PauseDetector): Timer {
                val timer = super.newTimer(id, config, pauseDetector)
                return object : Timer by timer {
                    private var recorded = false

                    override fun totalTime(unit: TimeUnit): Double {
                        if (!recorded) {
                            recorded = true
                            timer.record(Duration.ofMillis(100))
                        }
                        return timer.totalTime(unit)
                    }
                }
            }
        }
        try {
            val meters = changingRegistry
            meters.timer("http.server.requests", "status", "503").record(Duration.ofMillis(100))
            meters.timer("jvm.gc.pause").record(Duration.ofMillis(100))

            val result = service(endpoint("ping" to HealthIndicator { Health.up().build() }), meters).getStatus(99L)

            assertEquals(2L, result.http.requestCount)
            assertEquals(2L, result.http.serverErrorCount)
            assertEquals(100.0, result.http.averageDurationMillis)
            assertEquals(100.0, result.http.maxDurationMillis)
            assertEquals(2L, result.jvm.gcCollectionCount)
            assertEquals(200L, result.jvm.gcCollectionTimeMillis)
        } finally {
            changingRegistry.close()
        }
    }

    @Test
    fun `keeps counts but omits unreliable duration after bounded retries or meter failure`() {
        val changingRegistry = object : SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock()) {
            override fun newTimer(id: Meter.Id, config: DistributionStatisticConfig, pauseDetector: PauseDetector): Timer {
                val timer = super.newTimer(id, config, pauseDetector)
                return object : Timer by timer {
                    override fun totalTime(unit: TimeUnit): Double {
                        if (id.name == "jvm.gc.pause") error("simulated timer failure")
                        timer.record(Duration.ofMillis(100))
                        return timer.totalTime(unit)
                    }
                }
            }
        }
        try {
            val meters = changingRegistry
            meters.timer("http.server.requests", "status", "503").record(Duration.ofMillis(100))
            meters.timer("jvm.gc.pause").record(Duration.ofMillis(50))

            val result = service(endpoint("ping" to HealthIndicator { Health.up().build() }), meters).getStatus(99L)

            assertEquals("UP", result.status)
            assertEquals(7L, result.http.requestCount)
            assertEquals(7L, result.http.serverErrorCount)
            assertNull(result.http.averageDurationMillis)
            assertNull(result.http.maxDurationMillis)
            assertEquals(1L, result.jvm.gcCollectionCount)
            assertNull(result.jvm.gcCollectionTimeMillis)
        } finally {
            changingRegistry.close()
        }
    }

    @Test
    fun `reports GC counts and durations independently and hides each partial total`() {
        var failCount = false
        var failTime = false
        val meters = object : SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock()) {
            override fun newTimer(id: Meter.Id, config: DistributionStatisticConfig, pauseDetector: PauseDetector): Timer {
                val timer = super.newTimer(id, config, pauseDetector)
                if (id.getTag("action") != "mixed") return timer
                return object : Timer by timer {
                    override fun count(): Long {
                        check(!failCount) { "GC count unavailable" }
                        return timer.count()
                    }

                    override fun totalTime(unit: TimeUnit): Double {
                        check(!failTime) { "GC duration unavailable" }
                        return timer.totalTime(unit)
                    }
                }
            }
        }
        try {
            val young = meters.timer("jvm.gc.pause", "action", "young")
            val mixed = meters.timer("jvm.gc.pause", "action", "mixed")
            val service = service(endpoint("ping" to HealthIndicator { Health.up().build() }), meters)

            val zero = service.getStatus(99L).jvm
            assertEquals(0L, zero.gcCollectionCount)
            assertEquals(0L, zero.gcCollectionTimeMillis)

            young.record(Duration.ofMillis(30))
            mixed.record(Duration.ofMillis(50))
            val recorded = service.getStatus(99L).jvm
            assertEquals(2L, recorded.gcCollectionCount)
            assertEquals(80L, recorded.gcCollectionTimeMillis)

            failCount = true
            val missingCount = service.getStatus(99L).jvm
            assertNull(missingCount.gcCollectionCount)
            assertEquals(80L, missingCount.gcCollectionTimeMillis)

            failCount = false
            failTime = true
            val missingTime = service.getStatus(99L).jvm
            assertEquals(2L, missingTime.gcCollectionCount)
            assertNull(missingTime.gcCollectionTimeMillis)
        } finally {
            meters.close()
        }
    }

    @Test
    fun `keeps process and timer units invariant across meter registries`() {
        val millisecondsRegistry = object : SimpleMeterRegistry(SimpleConfig.DEFAULT, MockClock()) {
            override fun getBaseTimeUnit(): TimeUnit = TimeUnit.MILLISECONDS
        }
        try {
            val startMillis = 1_775_457_600_250L
            val expectedStartedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(startMillis), ZoneId.systemDefault())
            listOf(registry, millisecondsRegistry).forEach { meters ->
                TimeGauge.builder("process.start.time", startMillis, TimeUnit.MILLISECONDS) { it.toDouble() }
                    .strongReference(true)
                    .register(meters)
                TimeGauge.builder("process.uptime", 2400L, TimeUnit.MILLISECONDS) { it.toDouble() }
                    .strongReference(true)
                    .register(meters)
                meters.timer("http.server.requests", "status", "200").record(Duration.ofMillis(125))
                meters.timer("jvm.gc.pause").record(Duration.ofMillis(50))

                val result = service(endpoint("ping" to HealthIndicator { Health.up().build() }), meters)
                    .getStatus(99L)

                assertAll(
                    { assertEquals(expectedStartedAt, result.application.startedAt) },
                    { assertEquals(2L, result.application.uptimeSeconds) },
                    { assertEquals(125.0, result.http.averageDurationMillis!!, 0.001) },
                    { assertEquals(125.0, result.http.maxDurationMillis!!, 0.001) },
                    { assertEquals(50L, result.jvm.gcCollectionTimeMillis) },
                )
            }
        } finally {
            millisecondsRegistry.close()
        }
    }

    @Test
    fun `isolates a failing health contributor and retains its siblings and runtime metrics`() {
        registry.gaugeValue("system.cpu.count", 8.0)
        registry.timer("http.server.requests", "status", "200").record(Duration.ofMillis(100))
        val health = endpoint(
            "db" to CompositeHealthContributor.fromMap(
                mapOf(
                    "failing" to HealthIndicator { error("simulated contributor failure") },
                    "healthy" to HealthIndicator { Health.up().build() },
                ),
            ),
            "ping" to HealthIndicator { Health.up().build() },
        )

        val result = service(health).getStatus(99L)

        assertEquals("DOWN", result.status)
        assertEquals("DOWN", result.database.status)
        assertEquals(8, result.system.availableProcessors)
        assertEquals(1L, result.http.requestCount)
        assertEquals(
            mapOf("db" to "DOWN", "db.failing" to "DOWN", "db.healthy" to "UP", "ping" to "UP"),
            result.healthComponents.associate { it.id to it.status },
        )
    }

    @Test
    fun `keeps unrelated contributors when a composite contributor fails during enumeration`() {
        val availableComposite = CompositeHealthContributor.fromMap(
            mapOf("primary" to HealthIndicator { Health.up().build() }),
        )
        val composite = mock(CompositeHealthContributor::class.java)
        var enumerationFails = false
        `when`(composite.iterator()).thenAnswer {
            check(!enumerationFails) { "simulated enumeration failure" }
            availableComposite.iterator()
        }
        val contributors = DefaultHealthContributorRegistry().apply {
            registerContributor("storage", composite)
            registerContributor("ping", HealthIndicator { Health.up().build() })
        }
        val sampler = sampler(contributors)

        assertEquals("UP", service(sampler).getStatus(99L).healthComponents.single { it.id == "storage.primary" }.status)
        enumerationFails = true

        val failed = service(sampler).getStatus(99L)

        assertEquals("UP", failed.healthComponents.single { it.id == "ping" }.status)
        assertEquals("DOWN", failed.healthComponents.single { it.id == "storage" }.status)
        enumerationFails = false
        assertEquals("UP", service(sampler).getStatus(99L).healthComponents.single { it.id == "storage.primary" }.status)
    }

    @Test
    fun `reports unavailable health summary when the health tree cannot be collected`() {
        val health = mock(HealthEndpoint::class.java)
        `when`(health.health()).thenThrow(IllegalStateException("simulated health tree failure"))
        registry.gaugeValue("disk.free", 512.0)
        val access = mock(AdminAccessService::class.java)

        val result = AdminSystemStatusServiceImpl(access, health, registry, "ShopMall").getStatus(99L)

        verify(access).requireAdmin(99L)
        assertEquals("UNKNOWN", result.status)
        assertEquals("UNKNOWN", result.database.status)
        assertEquals("UNKNOWN", result.redis.status)
        assertTrue(result.healthComponents.isEmpty())
        assertEquals(512L, result.system.diskFreeBytes)
    }

    private fun service(health: AdminHealthStatusSampler, meters: SimpleMeterRegistry = registry) =
        AdminSystemStatusServiceImpl(mock(AdminAccessService::class.java), health, meters, "ShopMall")

    private fun endpoint(vararg indicators: Pair<String, HealthContributor>): AdminHealthStatusSampler {
        val contributors = DefaultHealthContributorRegistry()
        indicators.forEach { (name, indicator) -> contributors.registerContributor(name, indicator) }
        return sampler(contributors)
    }

    private fun sampler(contributors: DefaultHealthContributorRegistry): AdminHealthStatusSampler {
        val primary = mock(HealthEndpointGroup::class.java)
        `when`(primary.isMember(anyString())).thenReturn(true)
        `when`(primary.statusAggregator).thenReturn(StatusAggregator.getDefault())
        return AdminHealthStatusSampler(
            contributors,
            DefaultReactiveHealthContributorRegistry(),
            HealthEndpointGroups.of(primary, emptyMap()),
            HealthEndpointProperties(),
        )
    }

    private fun SimpleMeterRegistry.gaugeValue(name: String, value: Double) {
        Gauge.builder(name) { value }.register(this)
    }
}
