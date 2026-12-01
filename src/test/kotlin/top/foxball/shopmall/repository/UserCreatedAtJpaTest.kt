package top.foxball.shopmall.repository

import org.hibernate.cfg.Configuration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import top.foxball.shopmall.entity.jdbc.User
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Isolated("Changes the JVM default time zone")
class UserCreatedAtJpaTest {
    @Test
    fun `JPA inserts UTC creation time and preserves historical wall time when updating under a non UTC default`() {
        val previousTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        try {
            Configuration()
                .addAnnotatedClass(User::class.java)
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:user-created-at;MODE=PostgreSQL")
                .setProperty("hibernate.connection.username", "sa")
                .setProperty("hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.PhysicalNamingStrategySnakeCaseImpl")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .buildSessionFactory().use { sessions ->
                    val before = Instant.now().truncatedTo(ChronoUnit.MICROS)
                    val id = sessions.fromTransaction { session ->
                        val user = User(email = "creation@example.test", username = "creation")
                        session.persist(user)
                        requireNotNull(user.id)
                    }
                    val after = Instant.now().plus(1, ChronoUnit.MICROS)
                    val createdAt = sessions.fromTransaction { session ->
                        session.doReturningWork { connection ->
                            connection.prepareStatement("select created_at from users where id = ?").use { query ->
                                query.setLong(1, id)
                                query.executeQuery().use { rows ->
                                    assertTrue(rows.next())
                                    rows.getObject(1, LocalDateTime::class.java)
                                }
                            }
                        }
                    }
                    val storedInstant = createdAt.toInstant(ZoneOffset.UTC)
                    assertTrue(storedInstant in before..after, "Expected UTC creation time, stored $createdAt")

                    val historicalWallTime = LocalDateTime.of(2025, 2, 3, 23, 59, 10, 123_456_000)
                    sessions.inTransaction { session ->
                        session.doWork { connection ->
                            connection.prepareStatement("update users set created_at = ? where id = ?").use { update ->
                                update.setObject(1, historicalWallTime)
                                update.setLong(2, id)
                                assertEquals(1, update.executeUpdate())
                            }
                        }
                    }
                    sessions.inTransaction { session ->
                        val historical = session.find(User::class.java, id)
                        assertEquals(historicalWallTime, historical.createdAt)
                        historical.firstName = "Updated"
                    }
                    sessions.inTransaction { session ->
                        val historical = session.find(User::class.java, id)
                        assertEquals("Updated", historical.firstName)
                        assertEquals(historicalWallTime, historical.createdAt)
                    }
                }
        } finally {
            TimeZone.setDefault(previousTimeZone)
        }
    }
}
