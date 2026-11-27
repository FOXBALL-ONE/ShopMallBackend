package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.validation.constraints.NotBlank
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.authentication.RefreshCookieService
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AuthService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder

/**
 * @folder 管理端/会话
 */
@RestController
@Validated
@RequestMapping("/admin/api/session")
class AdminSessionController(
    private val adminAccessService: AdminAccessService,
    private val builder: ResponseBuilder,
    private val authService: AuthService,
    private val loginTokenAuthentication: LoginTokenAuthentication,
    private val refreshCookieService: RefreshCookieService,
) {
    /** @api 获取当前管理员或客服会话 */
    @GetMapping
    fun getSession(
        @AuthenticationPrincipal adminId: Long,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            val username: String,
            val email: String,
            @param:JsonProperty("first_name")
            val firstName: String,
            @param:JsonProperty("last_name")
            val lastName: String,
            val avatar: String?,
            val locale: String?,
            val currency: String?,
            val role: String,
        )

        val user = adminAccessService.requireTicketStaff(adminId)
        val rs = Response(
            id = requireNotNull(user.id),
            username = user.username,
            email = user.email,
            firstName = user.firstName,
            lastName = user.lastName,
            avatar = user.avatar,
            locale = user.locale,
            currency = user.currency,
            role = requireNotNull(adminAccessService.sessionRole(user)),
        )
        return builder.ok().data(rs).build()
    }

    /** @api 使用管理员或客服账号登录后台 */
    @PostMapping("/login")
    fun login(
        @RequestParam("identifier") @NotBlank identifier: String,
        @RequestParam("password") @NotBlank password: String,
        @RequestHeader("User-Agent", required = false) userAgent: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ResponseEntity<Response> {
        data class UserData(
            val username: String,
            val email: String,
            @param:JsonProperty("first_name")
            val firstName: String,
            @param:JsonProperty("last_name")
            val lastName: String,
            val avatar: String?,
            val locale: String?,
            val currency: String?,
            val role: String,
        )
        data class Response(
            @param:JsonProperty("access_token")
            val accessToken: String,
            @param:JsonProperty("expires_in")
            val expiresIn: Long,
            @param:JsonProperty("user_id")
            val userId: Long,
            @param:JsonProperty("user_info")
            val userInfo: UserData,
        )

        val clientIp = request.getHeader("X-Forwarded-For")
            ?.substringBefore(",")?.trim()?.takeIf { it.isNotEmpty() } ?: request.remoteAddr
        val result = authService.login(identifier, password, userAgent.orEmpty(), clientIp, adminSession = true)
        refreshCookieService.attachRefresh(response, result.refreshJwt, adminSession = true)
        val user = result.userInfo
        val rs = Response(
            result.accessToken,
            result.expiresIn,
            result.userId,
            UserData(user.username, user.email, user.firstName, user.lastName, user.avatar, user.locale, user.currency, user.role),
        )
        return builder.ok().data(rs).build()
    }

    /** @api 刷新后台会话 */
    @PostMapping("/refresh")
    fun refresh(
        @RequestHeader("User-Agent", required = false) userAgent: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("access_token")
            val accessToken: String,
            @param:JsonProperty("expires_in")
            val expiresIn: Long,
        )

        val refreshJwt = refreshCookieService.readAdminRefresh(request)
            ?: return builder.unauthorized().message("未提供刷新令牌").build()
        val result = loginTokenAuthentication.refresh(refreshJwt, userAgent.orEmpty(), adminSession = true)
        refreshCookieService.attachRefresh(response, result.refreshJwt, adminSession = true)
        val rs = Response(result.accessToken, result.expiresIn)
        return builder.ok().data(rs).build()
    }

    /** @api 退出后台会话 */
    @PostMapping("/logout")
    fun logout(request: HttpServletRequest, response: HttpServletResponse): ResponseEntity<Response> {
        loginTokenAuthentication.logout(refreshCookieService.readAdminRefresh(request), adminSession = true)
        refreshCookieService.clear(response, adminSession = true)
        return builder.ok().message("已退出").build()
    }
}
