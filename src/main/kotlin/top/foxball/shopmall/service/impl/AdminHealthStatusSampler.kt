package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointProperties
import org.springframework.boot.health.contributor.CompositeHealthContributor
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthContributor
import org.springframework.boot.health.contributor.HealthContributors
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.registry.DefaultHealthContributorRegistry
import org.springframework.boot.health.registry.HealthContributorRegistry
import org.springframework.boot.health.registry.ReactiveHealthContributorRegistry
import org.springframework.stereotype.Component

@Component
class AdminHealthStatusSampler(
    private val contributors: HealthContributorRegistry,
    private val reactiveContributors: ReactiveHealthContributorRegistry?,
    private val groups: HealthEndpointGroups,
    private val properties: HealthEndpointProperties,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun collect(): HealthDescriptor {
        val registered = reactiveContributors?.let { HealthContributors.of(contributors, it.asHealthContributors()) }
            ?: contributors
        val guarded = DefaultHealthContributorRegistry()
        registered.forEach { entry ->
            guarded.registerContributor(entry.name(), guardedContributor(entry.name(), entry.contributor()))
        }
        return HealthEndpoint(guarded, null, groups, properties.logging.slowIndicatorThreshold).health()
    }

    private fun guardedContributor(id: String, contributor: HealthContributor): HealthContributor = when (contributor) {
        is HealthIndicator -> HealthIndicator {
            try {
                contributor.health(true)
            } catch (ex: Exception) {
                logger.warn("Health check failed for {}", id, ex)
                Health.down().build()
            }
        }
        is CompositeHealthContributor -> try {
            CompositeHealthContributor.fromMap(
                contributor.associate { entry ->
                    entry.name() to guardedContributor("$id.${entry.name()}", entry.contributor())
                },
            )
        } catch (ex: Exception) {
            logger.warn("Unable to enumerate health contributors for {}", id, ex)
            HealthIndicator { Health.down().build() }
        }
    }
}
