package top.foxball.shopmall.authentication

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.dao.DataAccessException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import top.foxball.shopmall.config.DevTokenManager
import top.foxball.shopmall.handler.AccessTokenExpiredException
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.shared.RefreshTokenStore

/**
 * JWT 认证过滤器：受保护请求验签后复核账号状态、会话角色及撤销标识。
 *
 * 从 `Authorization: Bearer <jwt>` 取令牌，经 [JwtService.verifyDetailed] 校验签名 + 过期 + **类型必须为 ACCESS**
 * （refresh 当 Bearer 直接被拒，类型隔离的执行点），通过则把 `userId` 与 `ROLE_<role>` 写入
 * [SecurityContextHolder]。Access Token 过期时写入请求属性，交由 Security 的 entry point 返回专用异常；
 * 其他失败不设置认证，交由 `authorizeHttpRequests` 判定 401。
 *
 */
class JwtAuthenticationFilter(
    private val jwtService: JwtService,
    private val userRepository: UserRepository,
    private val adminAccess: AdminAccessService,
    private val store: RefreshTokenStore,
    private val devTokenManager: DevTokenManager,
) : OncePerRequestFilter() {

    // suspend 控制器完成时会触发 ASYNC 二次派发；无状态会话需要重新从 Bearer token 恢复认证。
    override fun shouldNotFilterAsyncDispatch(): Boolean = false

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val token = extractBearerToken(request)
        if (token != null && SecurityContextHolder.getContext().authentication == null) {
            when (val verification = jwtService.verifyDetailed(token, TokenType.ACCESS)) {
                is JwtService.VerificationResult.Valid -> {
                    val claims = verification.claims
                    if (currentSession(claims)) {
                        val authority = SimpleGrantedAuthority("ROLE_${claims.role}")
                        SecurityContextHolder.getContext().authentication =
                            UsernamePasswordAuthenticationToken(claims.userId, null, listOf(authority)).apply {
                                details = claims
                            }
                    }
                }
                is JwtService.VerificationResult.Expired -> {
                    if (!adminAccess.databaseEnabled || currentSession(verification.claims)) {
                        request.setAttribute(ACCESS_TOKEN_EXPIRED_ATTRIBUTE, AccessTokenExpiredException())
                    }
                }
                JwtService.VerificationResult.Invalid -> Unit
            }
        }
        filterChain.doFilter(request, response)
    }

    private fun currentSession(claims: JwtService.Claims): Boolean {
        return try {
            val user = userRepository.findById(claims.userId).orElse(null) ?: return false
            adminAccess.matchesSessionIdentity(user, claims) &&
                (!devTokenManager.isFixedToken(claims) || devTokenManager.fixedTokenUserId(claims) == claims.userId) &&
                (adminAccess.databaseEnabled || claims.sessionVersion == store.sessionVersion(claims.userId))
        } catch (_: DataAccessException) {
            false
        }
    }

    private fun extractBearerToken(request: HttpServletRequest): String? {
        val header = request.getHeader(AUTHORIZATION_HEADER) ?: return null
        if (!header.startsWith(BEARER_PREFIX, ignoreCase = true)) return null
        // 按前缀长度截取，兼容大小写不一的 scheme
        return header.substring(BEARER_PREFIX.length).trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        const val AUTHORIZATION_HEADER = "Authorization"
        const val BEARER_PREFIX = "Bearer "
        const val ACCESS_TOKEN_EXPIRED_ATTRIBUTE = "shopmall.access-token-expired"
    }
}
