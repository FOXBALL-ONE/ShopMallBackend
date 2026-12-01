package top.foxball.shopmall.config

import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.connection.ClusterInfo
import org.springframework.data.redis.connection.RedisClusterConnection
import org.springframework.data.redis.connection.RedisConnection
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.RedisServerCommands
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DetailedRedisHealthIndicatorTest {
    private val factory = mock(LettuceConnectionFactory::class.java).also { `when`(it.database).thenReturn(7) }
    private val indicator = DetailedRedisHealthIndicator(factory)

    @Test
    fun `samples the Boot factory database when URL and database property disagree`() {
        val connection = mock(RedisConnection::class.java)
        val commands = mock(RedisServerCommands::class.java)
        `when`(connection.serverCommands()).thenReturn(commands)
        `when`(commands.info()).thenReturn(standaloneInfo().apply {
            setProperty("maxclients", "100")
            setProperty("db0", "keys=2,expires=1,avg_ttl=250")
        })

        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration::class.java))
            .withUserConfiguration(DetailedRedisHealthIndicator::class.java)
            .withPropertyValues("spring.data.redis.url=redis://127.0.0.1:6379/7", "spring.data.redis.database=0")
            .withInitializer { context ->
                context.beanFactory.addBeanPostProcessor(object : BeanPostProcessor {
                    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                        if (bean is LettuceConnectionFactory) {
                            spy(bean).also { doReturn(connection).`when`(it).connection }
                        } else {
                            bean
                        }
                })
            }
            .run { context ->
                assertEquals(7, context.getBean(LettuceConnectionFactory::class.java).database)
                val health = context.getBean(DetailedRedisHealthIndicator::class.java).health()
                assertEquals(Status.UP, health.status)
                assertEquals(7, health.details["database"])
                assertEquals(5L, health.details["key_count"])
                assertEquals(4L, health.details["expiring_key_count"])
                assertEquals(1500L, health.details["average_ttl_ms"])
                verify(commands, never()).info("keyspace")
                verify(connection).close()
            }
    }

    @Test
    fun `retains server metrics when the factory does not expose the selected database`() {
        val unknownFactory = mock(RedisConnectionFactory::class.java)
        val connection = mock(RedisConnection::class.java)
        val commands = mock(RedisServerCommands::class.java)
        `when`(unknownFactory.connection).thenReturn(connection)
        `when`(connection.serverCommands()).thenReturn(commands)
        `when`(commands.info()).thenReturn(standaloneInfo())

        val health = DetailedRedisHealthIndicator(unknownFactory).health()

        assertEquals(Status.UP, health.status)
        assertEquals(1024L, health.details["used_memory_bytes"])
        assertNull(health.details["database"])
        assertNull(health.details["key_count"])
        assertNull(health.details["expiring_key_count"])
        assertNull(health.details["average_ttl_ms"])
        verify(connection).close()
    }

    @Test
    fun `retains standalone Redis details and releases connection when optional config lookup fails`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenReturn(standaloneInfo())
        `when`(commands.dbSize()).thenReturn(5L)
        `when`(commands.getConfig("maxclients")).thenThrow(IllegalStateException("simulated CONFIG failure"))

        val health = indicator.health()

        verify(connection).close()
        verify(commands, never()).dbSize()
        assertEquals(Status.UP, health.status)
        assertEquals(7, health.details["database"])
        assertEquals(5L, health.details["key_count"])
        assertEquals(4L, health.details["expiring_key_count"])
        assertEquals(1500L, health.details["average_ttl_ms"])
        assertEquals(1024L, health.details["used_memory_bytes"])
        assertEquals(25L, health.details["uptime_seconds"])
        assertNull(health.details["max_clients"])
    }

    @Test
    fun `reports zero keys only when keyspace sampling confirms an empty selected database`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenReturn(standaloneInfo().apply { remove("db7") })
        `when`(commands.info("keyspace")).thenReturn(Properties())

        val health = indicator.health()

        assertEquals(Status.UP, health.status)
        assertEquals(0L, health.details["key_count"])
        assertEquals(0L, health.details["expiring_key_count"])
        assertNull(health.details["average_ttl_ms"])
    }

    @Test
    fun `leaves unavailable keyspace counts absent while retaining other INFO details`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenReturn(standaloneInfo().apply { remove("db7") })
        `when`(commands.info("keyspace")).thenThrow(IllegalStateException("simulated keyspace lookup failure"))

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.UP, health.status)
        assertEquals(1024L, health.details["used_memory_bytes"])
        assertNull(health.details["key_count"])
        assertNull(health.details["expiring_key_count"])
        assertNull(health.details["average_ttl_ms"])
    }

    @Test
    fun `retains Redis health and INFO details if DBSIZE fails after INFO succeeds`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenReturn(standaloneInfo())
        `when`(commands.dbSize()).thenThrow(IllegalStateException("simulated DBSIZE failure"))

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.UP, health.status)
        assertEquals(1024L, health.details["used_memory_bytes"])
        assertEquals(4L, health.details["expiring_key_count"])
        assertEquals(5L, health.details["key_count"])
    }

    @Test
    fun `uses a coherent keyspace tuple when keys change after INFO`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenReturn(standaloneInfo())
        `when`(commands.dbSize()).thenReturn(2L)

        val health = indicator.health()

        assertEquals(Status.UP, health.status)
        assertEquals(5L, health.details["key_count"])
        assertEquals(4L, health.details["expiring_key_count"])
    }

    @Test
    fun `reports Redis DOWN when the connection cannot be acquired`() {
        `when`(factory.connection).thenThrow(IllegalStateException("simulated connection failure"))

        val health = indicator.health()

        assertEquals(Status.DOWN, health.status)
    }

    @Test
    fun `reports Redis DOWN and releases the connection when the main INFO probe fails`() {
        val connection = mock(RedisConnection::class.java)
        val commands = standaloneCommands(connection)
        `when`(commands.info()).thenThrow(IllegalStateException("simulated INFO failure"))

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.DOWN, health.status)
    }

    @Test
    fun `reports Redis cluster DOWN for an explicit fail state and releases connection`() {
        val connection = mock(RedisClusterConnection::class.java)
        `when`(factory.connection).thenReturn(connection)
        `when`(connection.clusterGetClusterInfo()).thenReturn(
            ClusterInfo(Properties().apply { setProperty("cluster_state", "fail") }),
        )

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.DOWN, health.status)
        assertEquals("cluster", health.details["mode"])
    }

    @Test
    fun `does not report a Redis cluster UP when its state is missing`() {
        val connection = mock(RedisClusterConnection::class.java)
        `when`(factory.connection).thenReturn(connection)
        `when`(connection.clusterGetClusterInfo()).thenReturn(ClusterInfo(Properties()))

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.UNKNOWN, health.status)
    }

    @Test
    fun `reports a Redis cluster UP when the cluster state is ok`() {
        val connection = mock(RedisClusterConnection::class.java)
        `when`(factory.connection).thenReturn(connection)
        `when`(connection.clusterGetClusterInfo()).thenReturn(
            ClusterInfo(Properties().apply {
                setProperty("cluster_state", "ok")
                setProperty("cluster_slots_ok", "16384")
                setProperty("cluster_known_nodes", "6")
            }),
        )

        val health = indicator.health()

        verify(connection).close()
        assertEquals(Status.UP, health.status)
        assertEquals(16384L, health.details["slots_up"])
        assertEquals(6L, health.details["known_nodes"])
        assertEquals("single_node", health.details["cluster_probe_scope"])
    }

    private fun standaloneCommands(connection: RedisConnection): RedisServerCommands {
        val commands = mock(RedisServerCommands::class.java)
        `when`(factory.connection).thenReturn(connection)
        `when`(connection.serverCommands()).thenReturn(commands)
        return commands
    }

    private fun standaloneInfo() = Properties().apply {
        setProperty("redis_version", "7.0.0")
        setProperty("db7", "keys=5,expires=4,avg_ttl=1500")
        setProperty("uptime_in_seconds", "25")
        setProperty("used_memory", "1024")
    }
}
