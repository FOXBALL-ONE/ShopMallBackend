package top.foxball.shopmall.controller

import jakarta.validation.Validation
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.MailService
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.shared.ResponseBuilder
import kotlin.test.assertTrue

class UserControllerTest {
    @Test
    fun `registration rejects usernames containing at sign before verifying code`() {
        val userService = mock(UserService::class.java)
        val mailService = mock(MailService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(UserController(userService, mailService, ResponseBuilder()))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()

        mvc.perform(
            post("/api/users/Register")
                .param("email", "customer@example.test")
                .param("username", "legacy@customer")
                .param("password", "password123")
                .param("verification_code", "123456"),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value("用户名不能包含 @"))

        verifyNoInteractions(userService, mailService)
    }

    @Test
    fun `registration persists verified email after code succeeds`() {
        val userService = mock(UserService::class.java)
        val mailService = mock(MailService::class.java)
        var createdUser: User? = null
        `when`(userService.createUser(anyUser())).thenAnswer { invocation ->
            invocation.getArgument<User>(0).also { createdUser = it }.apply { id = 7 }
        }
        val mockMvc = MockMvcBuilders.standaloneSetup(
            UserController(userService, mailService, ResponseBuilder()),
        ).build()

        mockMvc.perform(
            post("/api/users/Register")
                .header("User-Agent", "Browser")
                .param("email", "customer@example.com")
                .param("username", "customer")
                .param("password", "password123")
                .param("verification_code", "123456"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.email_verified").value(true))

        @Suppress("UNCHECKED_CAST")
        val preflight = ArgumentCaptor.forClass(Function0::class.java) as ArgumentCaptor<() -> Unit>
        verify(mailService).verifyCode(
            eq("customer@example.com") ?: "",
            eq("123456") ?: "",
            eq("Browser") ?: "",
            isNull(),
            preflight.capture() ?: {},
        )
        preflight.value.invoke()
        verify(userService).requireAvailableRegistrationIdentity("customer", "customer@example.com")
        assertTrue(requireNotNull(createdUser).emailVerified)
    }

    @Test
    fun `registration rejects a verification code that is not six digits`() {
        val controller = UserController(
            mock(UserService::class.java),
            mock(MailService::class.java),
            ResponseBuilder(),
        )
        val method = UserController::class.java.getMethod(
            "createUser",
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
        )
        val violations = Validation.buildDefaultValidatorFactory().use { factory ->
            factory.validator.forExecutables().validateParameters(
                controller,
                method,
                arrayOf<Any?>("Browser", "[REDACTED]", "customer", "password123", "12ab", null, null, false),
            )
        }

        assertTrue(violations.any { it.propertyPath.toString().endsWith("verificationCode") })
    }

    private fun anyUser(): User = org.mockito.ArgumentMatchers.any(User::class.java) ?: User()
}
