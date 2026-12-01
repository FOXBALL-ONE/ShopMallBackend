package top.foxball.shopmall.ratelimit

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Service
import org.springframework.web.util.ServletRequestPathUtils
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import top.foxball.shopmall.service.AdminAccessService
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads the live rate-limit policy from Redis and performs optimistic, versioned updates.
 *
 * Quota values are deliberately never cached. The one-entry cache contains only compiled
 * path patterns, keyed by the persisted settings generation, version, and raw rule text.
 */
@Service
class RateLimitSettingsService(
    private val redis: StringRedisTemplate,
    private val properties: RateLimitProperties,
    private val adminAccessService: AdminAccessService,
    private val metrics: RateLimitMetrics,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val matcherCache = AtomicReference<CompiledMatchers?>(null)

    fun getSettings(adminId: Long): RateLimitSettings {
        adminAccessService.requireAdmin(adminId)
        return getSettings()
    }

    /** Reads the current snapshot used by the request filter. */
    fun getSettings(): RateLimitSettings {
        val snapshot = try {
            redis.execute(readSettingsScript, listOf(SETTINGS_KEY))
        } catch (exception: RuntimeException) {
            throw RateLimitUnavailableException("Unable to read rate-limit settings", exception)
        } ?: throw RateLimitUnavailableException("Redis returned no rate-limit settings result")
        return parseSettingsSnapshot(snapshot)
    }

    private fun parseSettingsSnapshot(snapshot: List<*>): RateLimitSettings {
        if (snapshot.size == 1 && snapshot.first() == READ_RESULT_ABSENT) return defaultSettings()
        if (snapshot.size != SETTINGS_FIELDS.size + 1 || snapshot.first() != READ_RESULT_STORED) {
            throw InvalidRateLimitSettingsException()
        }

        return try {
            val fields = SETTINGS_FIELDS.zip(snapshot.drop(1).map { it as String? }).toMap()
            parseStoredSettings(fields)
        } catch (exception: Exception) {
            throw InvalidRateLimitSettingsException(exception)
        }
    }

    fun updateSettings(
        adminId: Long,
        command: UpdateRateLimitSettingsCommand,
    ): RateLimitSettingsUpdateResult {
        adminAccessService.requireAdmin(adminId)
        require(command.authenticatedRequestsPerMinute in RateLimitProperties.MIN_REQUESTS_PER_MINUTE..RateLimitProperties.MAX_REQUESTS_PER_MINUTE) {
            "authenticated_requests_per_minute must be between ${RateLimitProperties.MIN_REQUESTS_PER_MINUTE} " +
                "and ${RateLimitProperties.MAX_REQUESTS_PER_MINUTE}"
        }
        require(command.anonymousRequestsPerMinute in RateLimitProperties.MIN_REQUESTS_PER_MINUTE..RateLimitProperties.MAX_REQUESTS_PER_MINUTE) {
            "anonymous_requests_per_minute must be between ${RateLimitProperties.MIN_REQUESTS_PER_MINUTE} " +
                "and ${RateLimitProperties.MAX_REQUESTS_PER_MINUTE}"
        }
        require(command.expectedVersion >= 0) { "expected_version must not be negative" }
        require(command.expectedSettingsId.isNotBlank()) { "expected_settings_id must not be blank" }

        val normalizedPaths = RateLimitPathRules.normalize(command.excludedPaths)
        val previous = getSettings()
        val updatedAt = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        val rawPaths = normalizedPaths.joinToString("\n")
        val result = try {
            redis.execute(
                updateSettingsScript,
                listOf(SETTINGS_KEY),
                command.expectedVersion.toString(),
                command.enabled.toString(),
                command.authenticatedRequestsPerMinute.toString(),
                command.anonymousRequestsPerMinute.toString(),
                rawPaths,
                UUID.randomUUID().toString(),
                updatedAt,
                adminId.toString(),
                command.expectedSettingsId,
            )
        } catch (exception: RuntimeException) {
            throw RateLimitUnavailableException("Unable to update rate-limit settings", exception)
        } ?: throw RateLimitUnavailableException("Redis returned no rate-limit update result")

        val resultParts = result.split('|', limit = 3)
        return when (resultParts.firstOrNull()) {
            UPDATE_RESULT_UPDATED -> {
                if (resultParts.size != 3) {
                    throw RateLimitUnavailableException("Redis returned an invalid rate-limit update result")
                }
                val version = resultParts[1].toLongOrNull()?.takeIf { it > 0 }
                    ?: throw RateLimitUnavailableException("Redis returned an invalid rate-limit settings version")
                val settingsId = resultParts[2].takeIf { runCatching { UUID.fromString(it) }.isSuccess }
                    ?: throw RateLimitUnavailableException("Redis returned an invalid rate-limit settings generation")
                val settings = RateLimitSettings(
                    enabled = command.enabled,
                    windowSeconds = properties.windowSeconds,
                    authenticatedRequestsPerMinute = command.authenticatedRequestsPerMinute,
                    anonymousRequestsPerMinute = command.anonymousRequestsPerMinute,
                    excludedPaths = normalizedPaths,
                    version = version,
                    source = RateLimitSettingsSource.REDIS,
                    updatedAt = LocalDateTime.parse(updatedAt, DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                    updatedBy = adminId,
                    settingsId = settingsId,
                    excludedPathsRaw = rawPaths,
                )
                metrics.settingsUpdated()
                log.info(
                    "Rate-limit settings updated by administrator {}: enabled {} -> {}, authenticated {} -> {}, anonymous {} -> {}, version {}",
                    adminId,
                    previous.enabled,
                    command.enabled,
                    previous.authenticatedRequestsPerMinute,
                    command.authenticatedRequestsPerMinute,
                    previous.anonymousRequestsPerMinute,
                    command.anonymousRequestsPerMinute,
                    version,
                )
                RateLimitSettingsUpdateResult.Updated(settings)
            }

            UPDATE_RESULT_CONFLICT -> {
                if (resultParts.size != 2) {
                    throw RateLimitUnavailableException("Redis returned an invalid rate-limit conflict result")
                }
                val actualVersion = resultParts[1].toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw RateLimitUnavailableException("Redis returned an invalid rate-limit conflict version")
                RateLimitSettingsUpdateResult.Conflict(actualVersion)
            }

            else -> throw RateLimitUnavailableException("Redis returned an unknown rate-limit update result")
        }
    }

    /** Atomically updates only the runtime enforcement switch and update metadata. */
    fun updateEnabled(
        adminId: Long,
        enabled: Boolean,
        expectedVersion: Long,
        expectedSettingsId: String,
    ): RateLimitSettingsUpdateResult {
        adminAccessService.requireAdmin(adminId)
        require(expectedVersion >= 0) { "expected_version must not be negative" }
        require(expectedSettingsId.isNotBlank()) { "expected_settings_id must not be blank" }

        val previous = getSettings()
        val defaults = defaultSettings()
        val updatedAt = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        val result = try {
            redis.execute(
                updateEnabledScript,
                listOf(SETTINGS_KEY),
                expectedVersion.toString(),
                enabled.toString(),
                defaults.authenticatedRequestsPerMinute.toString(),
                defaults.anonymousRequestsPerMinute.toString(),
                defaults.excludedPathsRaw,
                UUID.randomUUID().toString(),
                updatedAt,
                adminId.toString(),
                expectedSettingsId,
            )
        } catch (exception: RuntimeException) {
            throw RateLimitUnavailableException("Unable to update API rate-limit switch", exception)
        } ?: throw RateLimitUnavailableException("Redis returned no API rate-limit switch update result")

        val resultParts = result.split('|', limit = ENABLED_UPDATE_RESULT_PARTS)
        return when (resultParts.firstOrNull()) {
            UPDATE_RESULT_UPDATED -> {
                if (resultParts.size != ENABLED_UPDATE_RESULT_PARTS) {
                    throw RateLimitUnavailableException("Redis returned an invalid API rate-limit switch update result")
                }
                try {
                    val version = resultParts[1].toLongOrNull()?.takeIf { it > 0 }
                        ?: throw IllegalArgumentException("Invalid settings version")
                    val settingsId = resultParts[2].takeIf { runCatching { UUID.fromString(it) }.isSuccess }
                        ?: throw IllegalArgumentException("Invalid settings generation")
                    val persistedEnabled = parseEnabled(resultParts[3])
                    require(persistedEnabled == enabled) { "Inconsistent switch state" }
                    val authenticated = parseQuota(resultParts[4], AUTHENTICATED_FIELD)
                    val anonymous = parseQuota(resultParts[5], ANONYMOUS_FIELD)
                    val rawPaths = resultParts[6]
                    val paths = RateLimitPathRules.parseStored(rawPaths)
                    val persistedUpdatedAt = LocalDateTime.parse(resultParts[7], DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    val persistedUpdatedBy = resultParts[8].toLongOrNull()?.takeIf { it > 0 }
                        ?: throw IllegalArgumentException("Invalid settings administrator")
                    require(persistedUpdatedBy == adminId) { "Inconsistent settings administrator" }
                    val settings = RateLimitSettings(
                        enabled = persistedEnabled,
                        windowSeconds = properties.windowSeconds,
                        authenticatedRequestsPerMinute = authenticated,
                        anonymousRequestsPerMinute = anonymous,
                        excludedPaths = paths,
                        version = version,
                        source = RateLimitSettingsSource.REDIS,
                        updatedAt = persistedUpdatedAt,
                        updatedBy = persistedUpdatedBy,
                        settingsId = settingsId,
                        excludedPathsRaw = rawPaths,
                    )
                    metrics.settingsUpdated()
                    log.info(
                        "Rate-limit switch updated by administrator {}: enabled {} -> {}, version {}",
                        adminId,
                        previous.enabled,
                        persistedEnabled,
                        version,
                    )
                    RateLimitSettingsUpdateResult.Updated(settings)
                } catch (exception: Exception) {
                    throw RateLimitUnavailableException("Redis returned an invalid API rate-limit switch snapshot", exception)
                }
            }

            UPDATE_RESULT_CONFLICT -> {
                if (resultParts.size != 2) {
                    throw RateLimitUnavailableException("Redis returned an invalid rate-limit conflict result")
                }
                val actualVersion = resultParts[1].toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw RateLimitUnavailableException("Redis returned an invalid rate-limit conflict version")
                RateLimitSettingsUpdateResult.Conflict(actualVersion)
            }

            else -> throw RateLimitUnavailableException("Redis returned an unknown API rate-limit switch update result")
        }
    }

    fun recoverSettings(
        adminId: Long,
        enabled: Boolean,
        authenticatedRequestsPerMinute: Int,
        anonymousRequestsPerMinute: Int,
        excludedPaths: List<String>,
        confirmReplacement: Boolean,
    ): RateLimitSettingsRecoveryResult {
        adminAccessService.requireAdmin(adminId)
        require(confirmReplacement) { "confirm_replacement must be true" }
        require(authenticatedRequestsPerMinute in RateLimitProperties.MIN_REQUESTS_PER_MINUTE..RateLimitProperties.MAX_REQUESTS_PER_MINUTE) {
            "authenticated_requests_per_minute must be between ${RateLimitProperties.MIN_REQUESTS_PER_MINUTE} and ${RateLimitProperties.MAX_REQUESTS_PER_MINUTE}"
        }
        require(anonymousRequestsPerMinute in RateLimitProperties.MIN_REQUESTS_PER_MINUTE..RateLimitProperties.MAX_REQUESTS_PER_MINUTE) {
            "anonymous_requests_per_minute must be between ${RateLimitProperties.MIN_REQUESTS_PER_MINUTE} and ${RateLimitProperties.MAX_REQUESTS_PER_MINUTE}"
        }
        val normalizedPaths = RateLimitPathRules.normalize(excludedPaths)
        val snapshot = try {
            redis.execute(readSettingsScript, listOf(SETTINGS_KEY), RECOVERY_SNAPSHOT)
        } catch (exception: RuntimeException) {
            throw RateLimitUnavailableException("Unable to read rate-limit recovery snapshot", exception)
        } ?: throw RateLimitUnavailableException("Redis returned no rate-limit recovery snapshot")
        val fingerprint = snapshot.firstOrNull() as? String
            ?: throw RateLimitUnavailableException("Redis returned an invalid rate-limit recovery snapshot")
        try {
            parseSettingsSnapshot(snapshot.drop(1))
            return RateLimitSettingsRecoveryResult.Conflict
        } catch (_: InvalidRateLimitSettingsException) {
            // The write script will atomically check that the observed invalid snapshot still exists.
        }

        val rawPaths = normalizedPaths.joinToString("\n")
        val settingsId = UUID.randomUUID().toString()
        val updatedAt = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        val result = try {
            redis.execute(
                recoverSettingsScript,
                listOf(SETTINGS_KEY),
                enabled.toString(),
                authenticatedRequestsPerMinute.toString(),
                anonymousRequestsPerMinute.toString(),
                rawPaths,
                settingsId,
                updatedAt,
                adminId.toString(),
                fingerprint,
            )
        } catch (exception: RuntimeException) {
            throw RateLimitUnavailableException("Unable to recover rate-limit settings", exception)
        } ?: throw RateLimitUnavailableException("Redis returned no rate-limit recovery result")
        if (result == UPDATE_RESULT_CONFLICT) return RateLimitSettingsRecoveryResult.Conflict
        val parts = result.split('|', limit = 3)
        if (parts.size != 3 || parts[0] != UPDATE_RESULT_UPDATED) {
            throw RateLimitUnavailableException("Redis returned an invalid rate-limit recovery result")
        }
        val version = parts[1].toLongOrNull()?.takeIf { it > 0 }
            ?: throw RateLimitUnavailableException("Redis returned an invalid recovered rate-limit version")
        val persistedId = parts[2].takeIf { it == settingsId }
            ?: throw RateLimitUnavailableException("Redis returned an invalid recovered rate-limit generation")
        val settings = RateLimitSettings(
            enabled = enabled,
            windowSeconds = properties.windowSeconds,
            authenticatedRequestsPerMinute = authenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = anonymousRequestsPerMinute,
            excludedPaths = normalizedPaths,
            version = version,
            source = RateLimitSettingsSource.REDIS,
            updatedAt = LocalDateTime.parse(updatedAt, DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            updatedBy = adminId,
            settingsId = persistedId,
            excludedPathsRaw = rawPaths,
        )
        metrics.settingsUpdated()
        log.warn("Rate-limit settings recovered by administrator {} at version {}", adminId, version)
        return RateLimitSettingsRecoveryResult.Recovered(settings)
    }

    /** Returns true only for a valid current request path and a configured Spring PathPattern match. */
    fun matchesExcludedPath(settings: RateLimitSettings, request: HttpServletRequest): Boolean {
        val rawPath = request.requestURI.removePrefix(request.contextPath)
        if (!RateLimitPathRules.isCanonicalRequestPath(rawPath)) return false

        val patterns = try {
            compiledMatchers(settings).patterns
        } catch (exception: Exception) {
            throw RateLimitUnavailableException("Unable to compile rate-limit exclusion paths", exception)
        }
        if (patterns.isEmpty()) return false

        val path = try {
            ServletRequestPathUtils.parseAndCache(request)
            ServletRequestPathUtils.getParsedRequestPath(request).pathWithinApplication()
        } catch (exception: Exception) {
            throw RateLimitUnavailableException("Unable to parse request path for rate limiting", exception)
        }
        return patterns.any { it.matches(path) }
    }

    private fun defaultSettings(): RateLimitSettings {
        val paths = RateLimitPathRules.normalize(properties.defaultExcludedPaths)
        val rawPaths = paths.joinToString("\n")
        return RateLimitSettings(
            enabled = properties.enabled,
            windowSeconds = properties.windowSeconds,
            authenticatedRequestsPerMinute = properties.defaultAuthenticatedRequestsPerMinute,
            anonymousRequestsPerMinute = properties.defaultAnonymousRequestsPerMinute,
            excludedPaths = paths,
            version = 0,
            source = RateLimitSettingsSource.DEFAULT,
            updatedAt = null,
            updatedBy = null,
            settingsId = DEFAULT_SETTINGS_ID,
            excludedPathsRaw = rawPaths,
        )
    }

    private fun parseStoredSettings(fields: Map<String, String?>): RateLimitSettings {
        // Hashes written before the runtime switch was introduced are safe to treat as enabled.
        // This preserves enforcement and lets the next successful admin update persist the field.
        val enabled = fields[ENABLED_FIELD]?.let(::parseEnabled) ?: true
        val authenticated = parseQuota(fields[AUTHENTICATED_FIELD], AUTHENTICATED_FIELD)
        val anonymous = parseQuota(fields[ANONYMOUS_FIELD], ANONYMOUS_FIELD)
        val rawPaths = fields[EXCLUDED_PATHS_FIELD]
            ?: throw IllegalArgumentException("Missing $EXCLUDED_PATHS_FIELD")
        val paths = RateLimitPathRules.parseStored(rawPaths)
        val settingsId = fields[SETTINGS_ID_FIELD]
            ?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
            ?: throw IllegalArgumentException("Missing or invalid $SETTINGS_ID_FIELD")
        val version = fields[VERSION_FIELD]
            ?.toLongOrNull()
            ?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Missing or invalid $VERSION_FIELD")
        val updatedAtRaw = fields[UPDATED_AT_FIELD]
            ?: throw IllegalArgumentException("Missing $UPDATED_AT_FIELD")
        val updatedAt = LocalDateTime.parse(updatedAtRaw, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        val updatedBy = fields[UPDATED_BY_FIELD]
            ?.toLongOrNull()
            ?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Missing or invalid $UPDATED_BY_FIELD")
        return RateLimitSettings(
            enabled = enabled,
            windowSeconds = properties.windowSeconds,
            authenticatedRequestsPerMinute = authenticated,
            anonymousRequestsPerMinute = anonymous,
            excludedPaths = paths,
            version = version,
            source = RateLimitSettingsSource.REDIS,
            updatedAt = updatedAt,
            updatedBy = updatedBy,
            settingsId = settingsId,
            excludedPathsRaw = rawPaths,
        )
    }

    private fun parseEnabled(raw: String): Boolean = when (raw) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException("Invalid $ENABLED_FIELD")
    }

    private fun parseQuota(raw: String?, field: String): Int = raw
        ?.toIntOrNull()
        ?.takeIf { it in RateLimitProperties.MIN_REQUESTS_PER_MINUTE..RateLimitProperties.MAX_REQUESTS_PER_MINUTE }
        ?: throw IllegalArgumentException("Missing or invalid $field")

    private fun compiledMatchers(settings: RateLimitSettings): CompiledMatchers {
        val current = matcherCache.get()
        if (current != null && current.matches(settings)) return current

        val storedPaths = RateLimitPathRules.parseStored(settings.excludedPathsRaw)
        if (storedPaths != settings.excludedPaths) {
            throw IllegalArgumentException("Rate-limit settings path snapshot is inconsistent")
        }
        val parser = PathPatternParser()
        val replacement = CompiledMatchers(
            settingsId = settings.settingsId,
            version = settings.version,
            excludedPathsRaw = settings.excludedPathsRaw,
            patterns = storedPaths.map(parser::parse),
        )
        matcherCache.set(replacement)
        return replacement
    }

    private data class CompiledMatchers(
        val settingsId: String,
        val version: Long,
        val excludedPathsRaw: String,
        val patterns: List<PathPattern>,
    ) {
        fun matches(settings: RateLimitSettings): Boolean =
            settingsId == settings.settingsId &&
                version == settings.version &&
                excludedPathsRaw == settings.excludedPathsRaw
    }

    private companion object {
        const val SETTINGS_KEY = "rate-limit:settings:v1"
        const val ENABLED_FIELD = "enabled"
        const val AUTHENTICATED_FIELD = "authenticated_requests_per_minute"
        const val ANONYMOUS_FIELD = "anonymous_requests_per_minute"
        const val EXCLUDED_PATHS_FIELD = "excluded_paths"
        const val SETTINGS_ID_FIELD = "settings_id"
        const val VERSION_FIELD = "version"
        const val UPDATED_AT_FIELD = "updated_at"
        const val UPDATED_BY_FIELD = "updated_by"
        const val DEFAULT_SETTINGS_ID = "default"
        const val READ_RESULT_ABSENT = "0"
        const val READ_RESULT_STORED = "1"
        const val READ_RESULT_INVALID = "E"
        const val UPDATE_RESULT_UPDATED = "1"
        const val UPDATE_RESULT_CONFLICT = "0"
        const val ENABLED_UPDATE_RESULT_PARTS = 9
        const val RECOVERY_SNAPSHOT = "recovery"

        val SETTINGS_FIELDS = listOf(
            ENABLED_FIELD,
            AUTHENTICATED_FIELD,
            ANONYMOUS_FIELD,
            EXCLUDED_PATHS_FIELD,
            SETTINGS_ID_FIELD,
            VERSION_FIELD,
            UPDATED_AT_FIELD,
            UPDATED_BY_FIELD,
        )

        val readSettingsSnapshotLua =
            """
                local function readSettingsSnapshot()
                    local kind = redis.call('TYPE', KEYS[1]).ok
                    if kind == 'none' then return {'$READ_RESULT_ABSENT'}, kind end
                    if kind ~= 'hash' then return {'$READ_RESULT_INVALID'}, kind end
                    local fields = redis.call('HMGET', KEYS[1], ${SETTINGS_FIELDS.joinToString(", ") { "'$it'" }})
                    table.insert(fields, 1, '$READ_RESULT_STORED')
                    return fields, kind
                end

                local function fingerprint(snapshot, kind)
                    return redis.sha1hex(cmsgpack.pack({kind, snapshot}))
                end
            """.trimIndent()

        val readSettingsScript = DefaultRedisScript(
            readSettingsSnapshotLua + "\n" + """
                local snapshot, kind = readSettingsSnapshot()
                if ARGV[1] == '$RECOVERY_SNAPSHOT' then
                    table.insert(snapshot, 1, fingerprint(snapshot, kind))
                end
                return snapshot
            """.trimIndent(),
            List::class.java,
        )

        val updateSettingsScript = DefaultRedisScript(
            """
                local exists = redis.call('EXISTS', KEYS[1])
                local rawVersion = redis.call('HGET', KEYS[1], 'version')
                local actual
                local settingsId
                if exists == 1 then
                    actual = tonumber(rawVersion)
                    settingsId = redis.call('HGET', KEYS[1], 'settings_id')
                    if not actual or actual < 1 or not settingsId then return 'E' end
                else
                    actual = 0
                    settingsId = '$DEFAULT_SETTINGS_ID'
                end
                if actual ~= tonumber(ARGV[1]) or settingsId ~= ARGV[9] then
                    return '0|' .. actual
                end
                if exists == 0 then settingsId = ARGV[6] end

                local nextVersion = actual + 1
                redis.call('HSET', KEYS[1],
                    'enabled', ARGV[2],
                    'authenticated_requests_per_minute', ARGV[3],
                    'anonymous_requests_per_minute', ARGV[4],
                    'excluded_paths', ARGV[5],
                    'settings_id', settingsId,
                    'version', nextVersion,
                    'updated_at', ARGV[7],
                    'updated_by', ARGV[8])
                return '1|' .. nextVersion .. '|' .. settingsId
            """.trimIndent(),
            String::class.java,
        )

        val updateEnabledScript = DefaultRedisScript(
            """
                local exists = redis.call('EXISTS', KEYS[1])
                local actual
                local settingsId
                local authenticated
                local anonymous
                local rawPaths
                if exists == 1 then
                    actual = tonumber(redis.call('HGET', KEYS[1], 'version'))
                    settingsId = redis.call('HGET', KEYS[1], 'settings_id')
                    authenticated = redis.call('HGET', KEYS[1], 'authenticated_requests_per_minute')
                    anonymous = redis.call('HGET', KEYS[1], 'anonymous_requests_per_minute')
                    rawPaths = redis.call('HGET', KEYS[1], 'excluded_paths')
                    if not actual or actual < 1 or not settingsId or not authenticated or not anonymous or not rawPaths then
                        return 'E'
                    end
                else
                    actual = 0
                    settingsId = '$DEFAULT_SETTINGS_ID'
                    authenticated = ARGV[3]
                    anonymous = ARGV[4]
                    rawPaths = ARGV[5]
                end
                if actual ~= tonumber(ARGV[1]) or settingsId ~= ARGV[9] then
                    return '0|' .. actual
                end
                if exists == 0 then settingsId = ARGV[6] end

                local nextVersion = actual + 1
                if exists == 1 then
                    redis.call('HSET', KEYS[1],
                        'enabled', ARGV[2],
                        'version', nextVersion,
                        'updated_at', ARGV[7],
                        'updated_by', ARGV[8])
                else
                    redis.call('HSET', KEYS[1],
                        'enabled', ARGV[2],
                        'authenticated_requests_per_minute', authenticated,
                        'anonymous_requests_per_minute', anonymous,
                        'excluded_paths', rawPaths,
                        'settings_id', settingsId,
                        'version', nextVersion,
                        'updated_at', ARGV[7],
                        'updated_by', ARGV[8])
                end
                return table.concat({
                    '1', nextVersion, settingsId, ARGV[2], authenticated, anonymous, rawPaths, ARGV[7], ARGV[8]
                }, '|')
            """.trimIndent(),
            String::class.java,
        )

        val recoverSettingsScript = DefaultRedisScript(
            readSettingsSnapshotLua + "\n" + """
                local snapshot, kind = readSettingsSnapshot()
                if kind == 'none' or fingerprint(snapshot, kind) ~= ARGV[8] then
                    return '$UPDATE_RESULT_CONFLICT'
                end
                local rawVersion = kind == 'hash' and redis.call('HGET', KEYS[1], '$VERSION_FIELD')
                local previous = rawVersion and string.match(rawVersion, '^%d+$') and tonumber(rawVersion)
                local nextVersion = '1'
                if previous and previous > 0 and previous < 9007199254740991 then
                    nextVersion = string.format('%.0f', previous + 1)
                end
                redis.call('DEL', KEYS[1])
                redis.call('HSET', KEYS[1],
                    'enabled', ARGV[1],
                    'authenticated_requests_per_minute', ARGV[2],
                    'anonymous_requests_per_minute', ARGV[3],
                    'excluded_paths', ARGV[4],
                    'settings_id', ARGV[5],
                    'version', nextVersion,
                    'updated_at', ARGV[6],
                    'updated_by', ARGV[7])
                return '1|' .. nextVersion .. '|' .. ARGV[5]
            """.trimIndent(),
            String::class.java,
        )
    }
}
