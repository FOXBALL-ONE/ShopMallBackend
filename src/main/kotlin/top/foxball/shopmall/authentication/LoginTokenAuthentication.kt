package top.foxball.shopmall.authentication

import org.springframework.stereotype.Service
import top.foxball.shopmall.authentication.annotation.AuthenticationService
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.shared.RefreshTokenStore

/**
 * 登录会话与令牌生命周期服务：双 Token（Access + Refresh）模型的签发、轮换、撤销与登录响应组装。
 *
 * - 访问令牌（access，HS256，typ=access，短有效期）：过滤器根据当前账号身份及会话标识复核后授予权限。
 * - 刷新令牌（refresh，typ=refresh，长有效期）：轮换状态落 Redis（[RefreshTokenStore]），支持原子轮换 +
 *   grace 重试 + 复用检测；走 HttpOnly Cookie（见 [RefreshCookieService]），不进响应体。
 * - 改密或停用：环境模式使用 [revokeAll]，数据库模式随账号变更提交新的 `auth_version`。
 *
 * 设计详见 `docs/dual-token-auth-design.md`。
 */
@Service
@AuthenticationService
interface LoginTokenAuthentication {

    /** 登录：签发 access + refresh（refresh 经 store 落 Redis），返回 access 与 refresh 两段。 */
    fun login(user: User, userAgent: String, adminSession: Boolean = false): LoginResult

    /**
     * 续期：用 refresh JWT 原子轮换，签发新 access + 新 refresh（滚动）。
     *
     * [refreshJwt] 来自 HttpOnly Cookie；[userAgent] 取请求头，须与签发时一致（UA 绑定）。
     * 失败（无效/过期/复用/用户禁用）抛 [top.foxball.shopmall.handler.TokenInvalidException] 或
     * [top.foxball.shopmall.handler.UserDisabledException]。
     */
    fun refresh(refreshJwt: String, userAgent: String, adminSession: Boolean = false): RefreshResult

    /** 登出：撤销当前 refresh 记录（按 [refreshJwt] 的 jti）。无记录或无效令牌幂等返回。 */
    fun logout(refreshJwt: String?, adminSession: Boolean = false)

    /** 环境模式撤销某用户的全部访问及刷新令牌。 */
    fun revokeAll(userId: Long)

    data class LoginResult(
        val accessToken: String,
        val expiresIn: Long,
        val userId: Long,
        val userInfo: UserInfo,
        /** 内部：登录签发的 refresh JWT，供控制器写 HttpOnly Cookie，不进响应体。 */
        val refreshJwt: String,
    ) {
        data class UserInfo(
            val username: String,
            val email: String,
            val firstName: String,
            val lastName: String,
            val avatar: String?,
            val role: String,
            val locale: String?,
            val currency: String?,
        )
    }

    /** 续期结果：新 access（进响应体）+ 新 refresh（写 cookie，滚动）。 */
    data class RefreshResult(
        val accessToken: String,
        val expiresIn: Long,
        /** 内部：滚动后的新 refresh JWT，供控制器写 Cookie，不进响应体。 */
        val refreshJwt: String,
    )
}
