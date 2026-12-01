package top.foxball.shopmall.logging

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.Mockito.mock
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.service.AdminAccessService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

@Testcontainers(disabledWithoutDocker = true)
class LoggingSettingsRedisIntegrationTest {
    @Test
    fun `logging saves require both the current generation and version including first save`() {
        val connectionFactory = LettuceConnectionFactory(redisContainer.host, redisContainer.getMappedPort(6379))
        connectionFactory.afterPropertiesSet()
        try {
            val redis = StringRedisTemplate(connectionFactory).apply { afterPropertiesSet() }
            val properties = LoggingProperties()
            val service = LoggingSettingsService(
                redis, properties, mock(AdminAccessService::class.java), ObjectMapper(), LoggingMetrics(SimpleMeterRegistry()),
            )
            val defaults = service.getSettings()
            val initial = UpdateLoggingSettingsCommand("INFO", emptyList(), defaults.outputTemplate, 0, defaults.settingsId)
            val first = assertIs<LoggingSettingsUpdateResult.Updated>(service.updateSettings(42, initial)).settings
            val staleForm = initial.copy(expectedVersion = first.version, expectedSettingsId = first.settingsId)

            redis.delete(LoggingSettingsService.SETTINGS_KEY)
            assertEquals(LoggingSettingsUpdateResult.Conflict(0), service.updateSettings(42, staleForm))
            val second = assertIs<LoggingSettingsUpdateResult.Updated>(
                service.updateSettings(43, initial.copy(rootLevel = "WARN")),
            ).settings

            assertEquals(first.version, second.version)
            assertNotEquals(first.settingsId, second.settingsId)
            assertEquals(LoggingSettingsUpdateResult.Conflict(second.version), service.updateSettings(42, staleForm))
            assertEquals(second, service.getSettings())

            val currentForm = staleForm.copy(expectedSettingsId = second.settingsId)
            val updated = assertIs<LoggingSettingsUpdateResult.Updated>(service.updateSettings(42, currentForm)).settings
            assertEquals(second.version + 1, updated.version)
            assertEquals(second.settingsId, updated.settingsId)
            assertEquals(LoggingSettingsUpdateResult.Conflict(updated.version), service.updateSettings(42, currentForm))
        } finally {
            connectionFactory.destroy()
        }
    }

    private companion object {
        @Container
        @JvmStatic
        val redisContainer = GenericContainer("redis:7.4-alpine").withExposedPorts(6379)
    }
}
