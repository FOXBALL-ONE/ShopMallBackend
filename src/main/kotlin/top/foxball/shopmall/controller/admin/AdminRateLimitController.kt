package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.ratelimit.RateLimitIncidentLog
import top.foxball.shopmall.ratelimit.RateLimitMetrics
import top.foxball.shopmall.ratelimit.RateLimitSettingsRecoveryResult
import top.foxball.shopmall.ratelimit.RateLimitSettingsUpdateResult
import top.foxball.shopmall.ratelimit.RateLimitSettingsService
import top.foxball.shopmall.ratelimit.RateLimitUnavailableException
import top.foxball.shopmall.ratelimit.UpdateRateLimitSettingsCommand
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDateTime

/** @folder 管理端/限速设置 */
@Validated
@RestController
@RequestMapping("/admin/api/rate-limit-settings")
class AdminRateLimitController(
    private val settingsService: RateLimitSettingsService,
    private val builder: ResponseBuilder,
    private val metrics: RateLimitMetrics,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val settingsRead = incident("settings read")
    private val settingsWrite = incident("settings replacement")
    private val switchWrite = incident("switch update")
    private val recoveryWrite = incident("settings recovery")

    /** @api 获取当前全局 API 限速设置 */
    @GetMapping
    fun getSettings(
        @AuthenticationPrincipal adminId: Long,
    ): ResponseEntity<Response> {
        data class Response(
            val enabled: Boolean,
            @param:JsonProperty("window_seconds") val windowSeconds: Long,
            @param:JsonProperty("authenticated_requests_per_minute") val authenticatedRequestsPerMinute: Int,
            @param:JsonProperty("anonymous_requests_per_minute") val anonymousRequestsPerMinute: Int,
            @param:JsonProperty("excluded_paths") val excludedPaths: List<String>,
            val version: Long,
            @param:JsonProperty("settings_id") val settingsId: String,
            val source: String,
            @param:JsonProperty("updated_at") val updatedAt: LocalDateTime?,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val settings = trackOperation(settingsRead) { settingsService.getSettings(adminId) }
        val rs = Response(
            enabled = settings.enabled,
            windowSeconds = settings.windowSeconds,
            authenticatedRequestsPerMinute = settings.authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = settings.anonymousRequestsPerMinute,
            excludedPaths = settings.excludedPaths,
            version = settings.version,
            settingsId = settings.settingsId,
            source = settings.source.name,
            updatedAt = settings.updatedAt,
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 完整替换全局 API 限速开关、额度和免限速路径 */
    @PutMapping
    fun updateSettings(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("authenticated_requests_per_minute") @Min(1) @Max(1000)
        authenticatedRequestsPerMinute: Int,
        @RequestParam("anonymous_requests_per_minute") @Min(1) @Max(1000)
        anonymousRequestsPerMinute: Int,
        @RequestParam("excluded_path", required = false) excludedPaths: List<String>?,
        @RequestParam("enabled") enabled: Boolean,
        @RequestParam("expected_version") @Min(0) expectedVersion: Long,
        @RequestParam("expected_settings_id") @NotBlank expectedSettingsId: String,
    ): ResponseEntity<Response> {
        data class ConflictResponse(
            @param:JsonProperty("actual_version") val actualVersion: Long,
        )

        data class Response(
            val enabled: Boolean,
            @param:JsonProperty("window_seconds") val windowSeconds: Long,
            @param:JsonProperty("authenticated_requests_per_minute") val authenticatedRequestsPerMinute: Int,
            @param:JsonProperty("anonymous_requests_per_minute") val anonymousRequestsPerMinute: Int,
            @param:JsonProperty("excluded_paths") val excludedPaths: List<String>,
            val version: Long,
            @param:JsonProperty("settings_id") val settingsId: String,
            val source: String,
            @param:JsonProperty("updated_at") val updatedAt: LocalDateTime?,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val command = UpdateRateLimitSettingsCommand(
            enabled = enabled,
            authenticatedRequestsPerMinute = authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = anonymousRequestsPerMinute,
            excludedPaths = excludedPaths ?: emptyList(),
            expectedVersion = expectedVersion,
            expectedSettingsId = expectedSettingsId,
        )
        val result = trackOperation(settingsWrite) { settingsService.updateSettings(adminId, command) }
        if (result is RateLimitSettingsUpdateResult.Conflict) {
            val rs = ConflictResponse(actualVersion = result.actualVersion)
            return builder.status(HttpStatus.CONFLICT)
                .message("限速设置已被其他管理员更新，请重新加载后再保存")
                .data(rs)
                .build()
        }

        val settings = (result as RateLimitSettingsUpdateResult.Updated).settings
        val rs = Response(
            enabled = settings.enabled,
            windowSeconds = settings.windowSeconds,
            authenticatedRequestsPerMinute = settings.authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = settings.anonymousRequestsPerMinute,
            excludedPaths = settings.excludedPaths,
            version = settings.version,
            settingsId = settings.settingsId,
            source = settings.source.name,
            updatedAt = settings.updatedAt,
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 仅更新全局 API 限速开关；同时支持 PUT 与 PATCH，额度和路径保持不变 */
    @RequestMapping(path = ["/enabled"], method = [RequestMethod.PUT, RequestMethod.PATCH])
    fun updateEnabled(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("enabled") enabled: Boolean,
        @RequestParam("expected_version") @Min(0) expectedVersion: Long,
        @RequestParam("expected_settings_id") @NotBlank expectedSettingsId: String,
    ): ResponseEntity<Response> {
        data class ConflictResponse(
            @param:JsonProperty("actual_version") val actualVersion: Long,
        )

        data class Response(
            val enabled: Boolean,
            @param:JsonProperty("window_seconds") val windowSeconds: Long,
            @param:JsonProperty("authenticated_requests_per_minute") val authenticatedRequestsPerMinute: Int,
            @param:JsonProperty("anonymous_requests_per_minute") val anonymousRequestsPerMinute: Int,
            @param:JsonProperty("excluded_paths") val excludedPaths: List<String>,
            val version: Long,
            @param:JsonProperty("settings_id") val settingsId: String,
            val source: String,
            @param:JsonProperty("updated_at") val updatedAt: LocalDateTime?,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val result = trackOperation(switchWrite) {
            settingsService.updateEnabled(adminId, enabled, expectedVersion, expectedSettingsId)
        }
        if (result is RateLimitSettingsUpdateResult.Conflict) {
            val rs = ConflictResponse(actualVersion = result.actualVersion)
            return builder.status(HttpStatus.CONFLICT)
                .message("限速设置已被其他管理员更新，请重新加载后再保存")
                .data(rs)
                .build()
        }

        val settings = (result as RateLimitSettingsUpdateResult.Updated).settings
        val rs = Response(
            enabled = settings.enabled,
            windowSeconds = settings.windowSeconds,
            authenticatedRequestsPerMinute = settings.authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = settings.anonymousRequestsPerMinute,
            excludedPaths = settings.excludedPaths,
            version = settings.version,
            settingsId = settings.settingsId,
            source = settings.source.name,
            updatedAt = settings.updatedAt,
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 在 Redis 策略损坏时恢复完整的全局 API 限速设置 */
    @PutMapping("/recover")
    fun recoverSettings(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("authenticated_requests_per_minute") @Min(1) @Max(1000)
        authenticatedRequestsPerMinute: Int,
        @RequestParam("anonymous_requests_per_minute") @Min(1) @Max(1000)
        anonymousRequestsPerMinute: Int,
        @RequestParam("excluded_path", required = false) excludedPaths: List<String>?,
        @RequestParam("enabled") enabled: Boolean,
        @RequestParam("confirm_replacement") confirmReplacement: Boolean,
    ): ResponseEntity<Response> {
        data class Response(
            val enabled: Boolean,
            @param:JsonProperty("window_seconds") val windowSeconds: Long,
            @param:JsonProperty("authenticated_requests_per_minute") val authenticatedRequestsPerMinute: Int,
            @param:JsonProperty("anonymous_requests_per_minute") val anonymousRequestsPerMinute: Int,
            @param:JsonProperty("excluded_paths") val excludedPaths: List<String>,
            val version: Long,
            @param:JsonProperty("settings_id") val settingsId: String,
            val source: String,
            @param:JsonProperty("updated_at") val updatedAt: LocalDateTime?,
            @param:JsonProperty("updated_by") val updatedBy: Long?,
        )

        val result = trackOperation(recoveryWrite) {
            settingsService.recoverSettings(
                adminId = adminId,
                enabled = enabled,
                authenticatedRequestsPerMinute = authenticatedRequestsPerMinute,
                anonymousRequestsPerMinute = anonymousRequestsPerMinute,
                excludedPaths = excludedPaths.orEmpty(),
                confirmReplacement = confirmReplacement,
            )
        }
        if (result == RateLimitSettingsRecoveryResult.Conflict) {
            return builder.status(HttpStatus.CONFLICT)
                .message("当前限速策略有效，或恢复期间配置发生变化，请重新加载后核对")
                .build()
        }
        val settings = (result as RateLimitSettingsRecoveryResult.Recovered).settings
        val rs = Response(
            enabled = settings.enabled,
            windowSeconds = settings.windowSeconds,
            authenticatedRequestsPerMinute = settings.authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = settings.anonymousRequestsPerMinute,
            excludedPaths = settings.excludedPaths,
            version = settings.version,
            settingsId = settings.settingsId,
            source = settings.source.name,
            updatedAt = settings.updatedAt,
            updatedBy = settings.updatedBy,
        )
        return builder.ok().data(rs).build()
    }

    private fun incident(operation: String) = RateLimitIncidentLog(
        log,
        "Rate-limit management $operation failed",
        "Rate-limit management $operation recovered",
    )

    private fun <T> trackOperation(incident: RateLimitIncidentLog, operation: () -> T): T {
        val result = try {
            operation()
        } catch (exception: RateLimitUnavailableException) {
            metrics.error()
            incident.recordFailure()
            throw exception
        }
        incident.recordSuccess()
        return result
    }
}
