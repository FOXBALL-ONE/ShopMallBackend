package top.foxball.shopmall.handler

import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import top.foxball.shopmall.controller.admin.AdminUserController
import top.foxball.shopmall.controller.UserController
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder

class SupportRoleException(
    val error: Error,
    message: String,
) : BusinessException(HttpStatus.CONFLICT, message) {
    enum class Error {
        SUPPORT_ROLE_SOURCE_DISABLED,
        SUPPORT_ACCOUNT_STATE_CONFLICT,
        AUTH_VERSION_CONFLICT,
    }
}

@Order(1)
@RestControllerAdvice(assignableTypes = [AdminUserController::class, UserController::class])
class SupportRoleExceptionHandler(private val builder: ResponseBuilder) {
    @ExceptionHandler(SupportRoleException::class)
    fun onSupportRoleConflict(ex: SupportRoleException): ResponseEntity<Response> =
        builder.status(ex.status).message(ex.message).data(mapOf("error" to ex.error.name)).build()
}
