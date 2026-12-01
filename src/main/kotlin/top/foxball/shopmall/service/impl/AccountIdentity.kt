package top.foxball.shopmall.service.impl

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import top.foxball.shopmall.handler.UserAlreadyExistsException
import top.foxball.shopmall.repository.UserRepository
import java.sql.SQLException

internal fun normalizeAccountEmail(email: String): String = email.trim().lowercase()

internal fun UserRepository.findUnambiguousEmailOwner(normalizedEmail: String): Long? =
    findIdsByNormalizedEmail(normalizedEmail, PageRequest.ofSize(2)).singleOrNull()

internal fun DataIntegrityViolationException.accountIdentityConflict(): UserAlreadyExistsException? {
    // PostgreSQL names the conflicting key columns and H2 includes them in the unique index definition.
    val violation = generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<SQLException>()
        .firstOrNull { it.sqlState == "23505" }
        ?: return null
    val field = Regex("""(?:\bkey\s*|\busers"?\s*)\(\s*"?(username|email)\b""", RegexOption.IGNORE_CASE)
        .find(violation.message.orEmpty())?.groupValues?.get(1)?.lowercase()
    return when (field) {
        "username" -> UserAlreadyExistsException("用户名已存在")
        "email" -> UserAlreadyExistsException("邮箱已存在")
        else -> null
    }
}
