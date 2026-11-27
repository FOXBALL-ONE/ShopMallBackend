package top.foxball.shopmall.repository

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
class SupportRoleMigrationIntegrationTest {
    @Test
    fun `upgrade from V2 preserves users and assignments and enforces audit version uniqueness`() {
        val flyway = Flyway.configure()
            .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            .locations("classpath:db/migration")
        flyway.target("2").load().migrate()

        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    insert into users (
                        id, username, email, password, role, status, email_verified, enabled,
                        marketing_consent, created_at, updated_at, first_name, last_name
                    ) values
                        (1, 'admin', 'admin@example.test', 'test-hash', 'ADMIN', 'ACTIVE',
                         true, true, false, current_timestamp, current_timestamp, 'Existing', 'Admin'),
                        (2, 'staff', 'staff@example.test', 'test-hash', 'CUSTOMER', 'ACTIVE',
                         true, true, false, current_timestamp, current_timestamp, null, null)
                    """.trimIndent(),
                )
                statement.executeUpdate(
                    """
                    insert into support_tickets (
                        id, customer_id, handled_by, version, priority, service_type, status,
                        subject, content, created_at, updated_at
                    ) values
                        (1, 1, 2, 4, 'LOW', 'PRE_SALES', 'OPEN', 'Legacy ticket', 'Question',
                         current_timestamp, current_timestamp)
                    """.trimIndent(),
                )

                flyway.target(MigrationVersion.LATEST).load().migrate()

                statement.executeQuery("select role, auth_version, first_name, last_name from users order by id").use { users ->
                    assertTrue(users.next())
                    assertEquals("ADMIN", users.getString("role"))
                    assertEquals(0L, users.getLong("auth_version"))
                    assertEquals("Existing", users.getString("first_name"))
                    assertEquals("Admin", users.getString("last_name"))
                    assertTrue(users.next())
                    assertEquals("CUSTOMER", users.getString("role"))
                    assertEquals(0L, users.getLong("auth_version"))
                    assertEquals("", users.getString("first_name"))
                    assertEquals("", users.getString("last_name"))
                }
                statement.executeQuery("select handled_by, version from support_tickets where id = 1").use { tickets ->
                    assertTrue(tickets.next())
                    assertEquals(2L, tickets.getLong("handled_by"))
                    assertEquals(4L, tickets.getLong("version"))
                }
                assertEquals(1, statement.executeUpdate("update users set role = 'SUPPORT', auth_version = 1 where id = 2"))
                val invalidRole = assertFailsWith<SQLException> {
                    statement.executeUpdate("update users set role = 'INVALID' where id = 2")
                }
                assertEquals("23514", invalidRole.sqlState)
                val negativeVersion = assertFailsWith<SQLException> {
                    statement.executeUpdate("update users set auth_version = -1 where id = 2")
                }
                assertEquals("23514", negativeVersion.sqlState)

                val changedAt = LocalDateTime.of(2026, 8, 6, 19, 25, 14)
                connection.prepareStatement(
                    """
                    insert into support_role_audit (
                        actor_id, user_id, operation, previous_role, role, previous_enabled, enabled,
                        previous_status, status, auth_version, changed_at, released_ticket_count
                    ) values (1, 2, 'GRANT', 'CUSTOMER', 'SUPPORT', true, true, 'ACTIVE', 'ACTIVE', 1, ?, 0)
                    """.trimIndent(),
                ).use { grant ->
                    grant.setObject(1, changedAt)
                    assertEquals(1, grant.executeUpdate())
                    assertEquals("23505", assertFailsWith<SQLException> { grant.executeUpdate() }.sqlState)
                }
                statement.executeQuery(
                    "select changed_at from support_role_audit where user_id = 2 and auth_version = 1",
                ).use { audit ->
                    assertTrue(audit.next())
                    assertEquals(changedAt, audit.getObject("changed_at", LocalDateTime::class.java))
                }
            }
        }
    }

    companion object {
        @Container
        @JvmStatic
        private val postgres = PostgreSQLContainer("postgres:17-alpine")
    }
}
