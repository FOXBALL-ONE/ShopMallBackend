package top.foxball.shopmall.authentication

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 令牌类型：`typ` claim 的取值，access 与 refresh 互不通用，由 [JwtService.verify] 的 `expectedType` 强校验。
 */
enum class TokenType { ACCESS, REFRESH }

/**
 * 纯逻辑 JWT（HS256，header.payload.signature）签发与校验。
 *
 * 不依赖 Spring、不读写 Redis，仅负责签名/验签；密钥由构造方注入（建议来自配置项，勿硬编码）。
 * 刷新令牌的轮换状态、会话族索引与撤销全部由调用方（`RefreshTokenStore` 等）经 Redis 管理，
 * 本类只负责：按 [TokenType] 决定写入哪些 claim、HS256 签发、验签 + 过期 + 类型 + role 白名单校验。
 *
 * 两类令牌共享同一 HS256 密钥（`shopmall.security.jwt.secret`），以 `typ` claim 区分：
 * - access：`sub`(userId) + `jti` + `typ=access` + `role` + `iat`/`exp`，短有效期（≤30min），无状态验签。
 * - refresh：`sub`(userId) + `jti` + `typ=refresh` + `fam`(族 UUID) + `iat`/`exp`，长有效期，jti 即 Redis 主键。
 *
 * 载荷中 `iat`/`exp` 为秒级 NumericDate（UTC 纪元秒），内存中以 [LocalDateTime]（UTC）表达，
 * 通过 [ZoneOffset.UTC] 与纪元秒互转并 [ChronoUnit.SECONDS] 截断，保证签发与回读的时间戳严格相等。
 * 验签失败 / 结构错误 / 类型不符 / role 非法一律返回 null，不抛异常外泄内部细节；
 * 已验签且声明结构合法的过期令牌会返回其 claims，调用方可据此区分 Access 与 Refresh 的过期响应。
 */
class JwtService(secret: String) {

    private val hmacKey = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
    private val headerSegment: String

    init {
        val headerJson = """{"alg":"HS256","typ":"JWT"}"""
        headerSegment = base64UrlEncode(headerJson.toByteArray(StandardCharsets.UTF_8))
    }

    /** 签发结果：携带原始 token 与时间戳，便于调用方落盘 Redis 与计算 TTL。 */
    data class IssuedToken(
        val token: String,
        val jti: String,
        val issuedAt: LocalDateTime,
        val expiresAt: LocalDateTime,
    )

    /**
     * 解析出的声明；验签失败、过期、类型不符或 role 非法时 [verify] 返回 null。
     *
     * - [familyId] 仅 refresh 有（会话族标识，复用检测按族撤销）；
     * - [role] 绑定签发时的会话身份。部署前签发的 refresh 可能无角色。
     * - 环境模式以 [supportGrant] 和 [sessionVersion] 校验授权，数据库模式以 [authVersion] 校验。
     */
    data class Claims(
        val userId: Long,
        val jti: String,
        val type: TokenType,
        val familyId: String?,
        val role: String?,
        val issuedAt: LocalDateTime,
        val expiresAt: LocalDateTime,
        val supportGrant: UUID? = null,
        val sessionVersion: UUID? = null,
        val development: Boolean = false,
        val adminSession: Boolean = false,
        val authVersion: Long? = null,
        val environmentAuthVersion: Long = 0,
    )

    /**
     * 令牌校验结果。签名、结构、类型或角色校验失败时为 [Invalid]；已通过这些校验时返回
     * [Valid] 或 [Expired]，以便调用方准确识别过期令牌的类型。
     */
    sealed interface VerificationResult {
        data class Valid(val claims: Claims) : VerificationResult
        data class Expired(val claims: Claims) : VerificationResult
        data object Invalid : VerificationResult
    }

    /**
     * 签发一张 JWT。[type] 决定写入哪些 claim：
     * - [TokenType.ACCESS]：写入 `role`，忽略 [familyId]；[role] 必须非 null 且在已知角色集内。
     * - [TokenType.REFRESH]：写入 `fam`，并用 [role] 绑定会话身份。
     *
     * [jti] 可显式传入（刷新轮换时由调用方预生成，供 Lua 原子写入 `replacedBy`），缺省随机。
     * [ttlSeconds] 必须大于 0；[jti] 必须是合法 UUID；access 的 [role] 与 refresh 的 [familyId] 必须满足各自约束。
     * 调用方误把 refresh 传成 access（或反之）的参数会在 require 阶段被快速发现。
     */
    fun issue(
        userId: Long,
        type: TokenType,
        ttlSeconds: Long,
        familyId: String? = null,
        role: String? = null,
        jti: String = UUID.randomUUID().toString(),
        supportGrant: UUID? = null,
        sessionVersion: UUID? = null,
        development: Boolean = false,
        adminSession: Boolean = false,
        authVersion: Long? = null,
        environmentAuthVersion: Long = 0,
    ): IssuedToken {
        require(ttlSeconds > 0) { "JWT 有效期必须大于 0" }
        require(runCatching { UUID.fromString(jti) }.isSuccess) { "jti 必须是合法 UUID" }
        when (type) {
            TokenType.ACCESS -> {
                require(role != null) { "access 令牌必须提供 role" }
            }
            TokenType.REFRESH -> {
                require(familyId != null) { "refresh 令牌必须提供 familyId" }
                require(runCatching { UUID.fromString(familyId) }.isSuccess) { "familyId 必须是合法 UUID" }
            }
        }
        require(role == null || role in KNOWN_ROLES) { "令牌的 role 不在已知角色集内" }
        require(validSessionBinding(role, supportGrant, sessionVersion, authVersion, adminSession)) {
            "令牌的授权模式、角色或会话入口不匹配"
        }
        require(environmentAuthVersion >= 0 && (authVersion == null || environmentAuthVersion == 0L)) {
            "环境会话版本无效"
        }
        require(!development || type == TokenType.ACCESS && role == "ADMIN") { "开发令牌必须是管理员访问令牌" }
        // iat/exp 约定为秒级，统一截断到秒，使签发与回读的时间戳严格相等；以 UTC 表达以匹配 JWT 纪元定义
        val now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
        val exp = now.plusSeconds(ttlSeconds)
        val payload = buildString {
            append("""{"sub":"$userId","jti":"$jti","typ":"${type.name.lowercase()}"""")
            if (type == TokenType.REFRESH) append(""","fam":"$familyId"""")
            if (role != null) append(""","role":"$role"""")
            if (supportGrant != null) append(""","grant":"$supportGrant"""")
            if (sessionVersion != null) append(""","ver":"$sessionVersion"""")
            if (authVersion != null) append(""","auth_version":$authVersion""")
            if (environmentAuthVersion > 0) append(""","env_auth_version":$environmentAuthVersion""")
            if (development) append(""","dev":true""")
            if (adminSession) append(""","aud":"admin"""")
            else if (authVersion != null) append(""","aud":"storefront"""")
            append(""","iat":${now.toEpochSecond(ZoneOffset.UTC)},"exp":${exp.toEpochSecond(ZoneOffset.UTC)}}""")
        }
        val payloadSegment = base64UrlEncode(payload.toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$headerSegment.$payloadSegment"
        val signature = base64UrlEncode(sign(signingInput.toByteArray(StandardCharsets.UTF_8)))
        return IssuedToken(
            token = "$signingInput.$signature",
            jti = jti,
            issuedAt = now,
            expiresAt = exp,
        )
    }

    /**
     * 验签 + 过期 +（可选）类型校验；任一失败返回 null，不抛异常外泄内部细节。
     *
     * - 签名/结构/过期：常规校验。
     * - `typ` claim：必须存在且为 `access`/`refresh`，缺失或非法值返回 null。
     * - `role`（access）：必须存在且在 [KNOWN_ROLES] 白名单内，未知角色返回 null（防静默越权降级，见设计文档 §3.1）。
     * - `fam`（refresh）：必须存在且为合法 UUID。
     * - [expectedType]：非 null 时，`claims.type != expectedType` 即返回 null——这是防止 refresh 当 access（或反之）的最后防线。
     */
    fun verify(token: String, expectedType: TokenType? = null): Claims? {
        return (verifyDetailed(token, expectedType) as? VerificationResult.Valid)?.claims
    }

    /**
     * 与 [verify] 相同地校验签名、结构与类型，但会保留已验签令牌的过期状态，供鉴权层返回
     * Access / Refresh Token 专用的过期响应。调用方不得把 [VerificationResult.Expired] 视为已认证。
     */
    fun verifyDetailed(token: String, expectedType: TokenType? = null): VerificationResult {
        return try {
            val parts = token.split(".")
            if (parts.size != 3) return VerificationResult.Invalid
            val signingInput = "${parts[0]}.${parts[1]}"
            // 常量时间比较签名，避免计时侧信道
            val expected = base64UrlEncode(sign(signingInput.toByteArray(StandardCharsets.UTF_8)))
            if (!MessageDigest.isEqual(
                    expected.toByteArray(StandardCharsets.UTF_8),
                    parts[2].toByteArray(StandardCharsets.UTF_8),
                )
            ) return VerificationResult.Invalid
            val payload = String(base64UrlDecode(parts[1]), StandardCharsets.UTF_8)
            val claims = parseClaims(payload) ?: return VerificationResult.Invalid
            if (expectedType != null && claims.type != expectedType) return VerificationResult.Invalid
            if (!LocalDateTime.now(ZoneOffset.UTC).isBefore(claims.expiresAt)) {
                VerificationResult.Expired(claims)
            } else {
                VerificationResult.Valid(claims)
            }
        } catch (e: Exception) {
            VerificationResult.Invalid
        }
    }

    private fun sign(input: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(hmacKey)
        return mac.doFinal(input)
    }

    /**
     * 解析 payload 为 [Claims]。
     *
     * 校验顺序：`typ`（必填，缺失或非法 → null）→ `sub` → `jti`（UUID 合法性）→ `iat`/`exp`。
     * 再按类型分支：access 必须有 `role` 且在 [KNOWN_ROLES] 白名单内，未知或缺失 → null（防静默越权降级）；
     * refresh 必须有 `fam` 且为合法 UUID，缺失 → null。
     */
    private fun parseClaims(payload: String): Claims? {
        val typStr = TYP_REGEX.find(payload)?.groupValues?.get(1) ?: return null
        val type = when (typStr) {
            "access" -> TokenType.ACCESS
            "refresh" -> TokenType.REFRESH
            else -> return null
        }
        val sub = SUB_REGEX.find(payload)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val jti = JTI_REGEX.find(payload)?.groupValues?.get(1) ?: return null
        runCatching { UUID.fromString(jti) }.getOrNull() ?: return null
        val iat = IAT_REGEX.find(payload)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val exp = EXP_REGEX.find(payload)?.groupValues?.get(1)?.toLongOrNull() ?: return null

        val role = ROLE_REGEX.find(payload)?.groupValues?.get(1)
        if (role == null && type == TokenType.ACCESS || role != null && role !in KNOWN_ROLES) return null
        val familyId = if (type == TokenType.REFRESH) {
            val fam = FAM_REGEX.find(payload)?.groupValues?.get(1) ?: return null
            runCatching { UUID.fromString(fam) }.getOrNull() ?: return null
            fam
        } else null
        val supportGrant = GRANT_REGEX.find(payload)?.groupValues?.get(1)?.let(UUID::fromString)
        val sessionVersion = VERSION_REGEX.find(payload)?.groupValues?.get(1)?.let(UUID::fromString)
        val authVersion = AUTH_VERSION_REGEX.find(payload)?.groupValues?.get(1)?.toLongOrNull()
        if (authVersion == null && AUTH_VERSION_PROPERTY.containsMatchIn(payload)) return null
        val environmentAuthVersion = if (ENV_AUTH_VERSION_PROPERTY.containsMatchIn(payload)) {
            if (authVersion != null) return null
            ENV_AUTH_VERSION_REGEX.find(payload)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
                ?: return null
        } else 0L
        val audience = AUDIENCE_REGEX.find(payload)?.groupValues?.get(1)
        if (audience != "admin" && audience != if (authVersion == null) null else "storefront") return null
        val adminSession = audience == "admin"
        if (!validSessionBinding(role, supportGrant, sessionVersion, authVersion, adminSession)) return null

        return Claims(
            userId = sub,
            jti = jti,
            type = type,
            familyId = familyId,
            role = role,
            issuedAt = LocalDateTime.ofEpochSecond(iat, 0, ZoneOffset.UTC),
            expiresAt = LocalDateTime.ofEpochSecond(exp, 0, ZoneOffset.UTC),
            supportGrant = supportGrant,
            sessionVersion = sessionVersion,
            development = DEV_REGEX.containsMatchIn(payload),
            adminSession = adminSession,
            authVersion = authVersion,
            environmentAuthVersion = environmentAuthVersion,
        )
    }

    private fun validSessionBinding(
        role: String?,
        supportGrant: UUID?,
        sessionVersion: UUID?,
        authVersion: Long?,
        adminSession: Boolean,
    ): Boolean {
        if (authVersion != null && (authVersion < 0 || role == null || sessionVersion != null)) return false
        if ((supportGrant != null) != (role == "SUPPORT" && authVersion == null)) return false
        if (adminSession) return role == "ADMIN" || role == "SUPPORT"
        return role != "SUPPORT"
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun base64UrlDecode(segment: String): ByteArray =
        Base64.getUrlDecoder().decode(segment)

    private companion object {
        /** 已知角色白名单；新增角色时须同步此集合，否则带新角色的 access 会被 verify 判为非法（防静默越权降级）。 */
        val KNOWN_ROLES: Set<String> = setOf("CUSTOMER", "ADMIN", "SUPPORT")

        val SUB_REGEX = Regex(""""sub"\s*:\s*"?(\d+)"?""")
        val JTI_REGEX = Regex(""""jti"\s*:\s*"([0-9a-fA-F-]{36})"""")
        val IAT_REGEX = Regex(""""iat"\s*:\s*(\d+)""")
        val EXP_REGEX = Regex(""""exp"\s*:\s*(\d+)""")
        val TYP_REGEX = Regex(""""typ"\s*:\s*"(access|refresh)"""")
        val FAM_REGEX = Regex(""""fam"\s*:\s*"([0-9a-fA-F-]{36})"""")
        // role 放宽为大写+下划线，避免新增角色时正则失配；真正的约束放在 parseClaims 的白名单校验里
        val ROLE_REGEX = Regex(""""role"\s*:\s*"([A-Z_]+)"""")
        val GRANT_REGEX = Regex(""""grant"\s*:\s*"([^"]*)"""")
        val VERSION_REGEX = Regex(""""ver"\s*:\s*"([^"]*)"""")
        val AUTH_VERSION_PROPERTY = Regex(""""auth_version"\s*:""")
        val AUTH_VERSION_REGEX = Regex(""""auth_version"\s*:\s*(\d+)\s*[,}]""")
        val ENV_AUTH_VERSION_PROPERTY = Regex(""""env_auth_version"\s*:""")
        val ENV_AUTH_VERSION_REGEX = Regex(""""env_auth_version"\s*:\s*(\d+)\s*[,}]""")
        val DEV_REGEX = Regex(""""dev"\s*:\s*true\b""")
        val AUDIENCE_REGEX = Regex(""""aud"\s*:\s*"([^"]*)"""")
    }
}
