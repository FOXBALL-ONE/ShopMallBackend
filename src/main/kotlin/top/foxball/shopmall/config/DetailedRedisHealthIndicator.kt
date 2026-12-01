package top.foxball.shopmall.config

import org.springframework.boot.health.contributor.AbstractHealthIndicator
import org.springframework.boot.health.contributor.Health
import org.springframework.data.redis.connection.RedisClusterConnection
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.RedisConnectionUtils
import org.springframework.stereotype.Component
import java.util.Properties

@Component("redisHealthIndicator")
class DetailedRedisHealthIndicator(
    private val redisConnectionFactory: RedisConnectionFactory,
) : AbstractHealthIndicator("Redis health check failed") {
    override fun doHealthCheck(builder: Health.Builder) {
        val connection = RedisConnectionUtils.getConnection(redisConnectionFactory)
        try {
            if (connection is RedisClusterConnection) {
                builder.withDetail("mode", "cluster")
                    .withDetail("role", "cluster")
                    .withDetail("cluster_probe_scope", "single_node")
                val cluster = connection.clusterGetClusterInfo()
                builder.withDetails(
                    linkedMapOf(
                        "cluster_size" to cluster.clusterSize,
                        "known_nodes" to cluster.knownNodes,
                        "slots_up" to cluster.slotsOk,
                        "slots_fail" to cluster.slotsFail,
                    ).filterValues { it != null },
                )
                when (cluster.state?.trim()?.lowercase()) {
                    "ok" -> builder.up()
                    "fail" -> builder.down()
                    else -> builder.unknown()
                }
                return
            }

            val commands = connection.serverCommands()
            val info = commands.info()
            val maxClients = info.longValue("maxclients") ?: runCatching {
                commands.getConfig("maxclients").longValue("maxclients")
            }.getOrNull()
            val database = (redisConnectionFactory as? LettuceConnectionFactory)?.database
            val databaseKey = database?.let { "db$it" }
            // INFO omits empty databases and the Properties response does not retain section headers.
            val keyspaceInfo = databaseKey?.let { key ->
                info.takeIf { it.containsKey(key) } ?: runCatching { commands.info("keyspace") }.getOrNull()
            }
            val databaseInfo = databaseKey?.let { keyspaceInfo?.getProperty(it) }
            val keyspace = databaseInfo
                ?.split(',')
                ?.mapNotNull { field ->
                    val separator = field.indexOf('=')
                    if (separator <= 0) null else field.substring(0, separator) to field.substring(separator + 1)
                }
                ?.toMap()
                .orEmpty()
            val emptyDatabase = keyspaceInfo != null && databaseInfo == null
            val keyCount = if (emptyDatabase) 0L else keyspace["keys"]?.toLongOrNull()?.takeIf { it >= 0 }
            val expiringKeyCount = if (emptyDatabase) 0L else keyspace["expires"]?.toLongOrNull()
                ?.takeIf { keyCount != null && it in 0..keyCount }
            val averageTtlMillis = keyspace["avg_ttl"]?.toLongOrNull()
                ?.takeIf { expiringKeyCount != null && expiringKeyCount > 0 && it >= 0 }

            builder.withDetails(
                linkedMapOf(
                    "version" to info.getProperty("redis_version"),
                    "mode" to info.getProperty("redis_mode"),
                    "role" to info.getProperty("role"),
                    "database" to database,
                    "key_count" to keyCount,
                    "expiring_key_count" to expiringKeyCount,
                    "average_ttl_ms" to averageTtlMillis,
                    "uptime_seconds" to info.longValue("uptime_in_seconds"),
                    "used_memory_bytes" to info.longValue("used_memory"),
                    "peak_memory_bytes" to info.longValue("used_memory_peak"),
                    "max_memory_bytes" to info.longValue("maxmemory"),
                    "connected_clients" to info.longValue("connected_clients"),
                    "max_clients" to maxClients,
                    "blocked_clients" to info.longValue("blocked_clients"),
                    "total_commands_processed" to info.longValue("total_commands_processed"),
                    "operations_per_second" to info.longValue("instantaneous_ops_per_sec"),
                    "keyspace_hits" to info.longValue("keyspace_hits"),
                    "keyspace_misses" to info.longValue("keyspace_misses"),
                    "evicted_keys" to info.longValue("evicted_keys"),
                ).filterValues { it != null },
            ).up()
        } finally {
            RedisConnectionUtils.releaseConnection(connection, redisConnectionFactory)
        }
    }

    private fun Properties.longValue(name: String): Long? = getProperty(name)?.toLongOrNull()
}
