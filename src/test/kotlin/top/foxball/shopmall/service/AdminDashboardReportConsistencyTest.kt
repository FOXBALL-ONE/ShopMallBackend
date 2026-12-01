package top.foxball.shopmall.service

import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.repository.AdminDailyCustomerCount
import top.foxball.shopmall.repository.AdminDailyOrderCount
import top.foxball.shopmall.repository.AdminDailyRevenue
import top.foxball.shopmall.repository.AdminDashboardReportRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminDashboardService
import top.foxball.shopmall.service.AdminOperationsPeriod
import top.foxball.shopmall.service.AdminRevenueAmount
import top.foxball.shopmall.service.impl.AdminDashboardServiceImpl
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminDashboardReportConsistencyTest {
    private val day = LocalDate.of(2026, 8, 1)
    private val from = day.atStartOfDay()
    private val until = day.plusDays(1).atStartOfDay()
    private val paidAmount = BigDecimal("24.50")

    @Test
    fun `orders use UTC boundaries and customers use stored dates across database session zones`() {
        for (sessionZone in listOf("UTC", "+08:00", "America/New_York")) {
            withDatabase(sessionZone) { jdbc ->
                insertOrder(jdbc, 1, from.minusSeconds(1).atOffset(ZoneOffset.UTC), "USD", BigDecimal("1.00"))
                insertOrder(jdbc, 2, from.atOffset(ZoneOffset.UTC), "CNY", BigDecimal("2.00"))
                insertOrder(jdbc, 3, until.minusSeconds(1).atOffset(ZoneOffset.UTC), "USD", BigDecimal("3.00"))
                insertOrder(jdbc, 4, until.atOffset(ZoneOffset.UTC), "JPY", BigDecimal("400"))
                // Rows may contain a legacy local time or a new UTC value. Neither stores an offset.
                for (createdAt in listOf(from.minusSeconds(1), from, until.minusSeconds(1), until)) {
                    jdbc.update(
                        "INSERT INTO users (created_at, role, status) VALUES (?, 'CUSTOMER', 'ACTIVE')",
                        createdAt,
                    )
                }
                val repository = AdminDashboardReportRepository(jdbc)

                assertAll(
                    "order report in session zone $sessionZone",
                    Executable {
                        assertEquals(
                            listOf(AdminDailyOrderCount(day, orders = 2, paidOrders = 2)),
                            repository.findDailyOrderCounts(from, until),
                        )
                    },
                    Executable {
                        assertEquals(
                            listOf(AdminDailyCustomerCount(day, customers = 2)),
                            repository.findDailyCustomerCounts(from, until),
                        )
                    },
                    Executable {
                        assertEquals(
                            listOf(
                                AdminDailyRevenue(day, "CNY", BigDecimal("2.00")),
                                AdminDailyRevenue(day, "USD", BigDecimal("3.00")),
                            ),
                            repository.findDailyRevenue(from, until),
                        )
                    },
                )
            }
        }
    }

    @Test
    fun `empty 90 day report has zero periods and one zero row per day`() {
        withDatabase("UTC") { jdbc ->
            val report = service(AdminDashboardReportRepository(jdbc)).operations(adminId = 99, days = 90)
            val empty = AdminOperationsPeriod(orders = 0, paidOrders = 0, newCustomers = 0, revenue = emptyList())

            assertEquals(90, report.periodDays)
            assertEquals(empty, report.currentPeriod)
            assertEquals(empty, report.previousPeriod)
            assertEquals(90, report.daily.size)
            assertTrue(report.daily.zipWithNext().all { (a, b) -> a.date.plusDays(1) == b.date })
            assertTrue(report.daily.all { row ->
                row.orders == 0L && row.paidOrders == 0L && row.newCustomers == 0L && row.revenue.isEmpty()
            })
        }
    }

    @Test
    fun `operations keeps paid count and revenue in the same snapshot when payment commits between reads`() {
        withDatabase("UTC") { jdbc ->
            val createdAt = LocalDate.now(ZoneOffset.UTC).minusDays(1).atTime(12, 0).atOffset(ZoneOffset.UTC)
            insertOrder(jdbc, 1, createdAt, "USD", paidAmount, paidAt = null)
            val writer = Executors.newSingleThreadExecutor()
            try {
                val repository = object : AdminDashboardReportRepository(jdbc) {
                    override fun findDailyOrderCounts(
                        from: LocalDateTime,
                        until: LocalDateTime,
                    ): List<AdminDailyOrderCount> {
                        val counts = super.findDailyOrderCounts(from, until)
                        val update = writer.submit<Int> {
                            jdbc.update(
                                "UPDATE orders SET status = 'PAID', paid_at = ? WHERE id = ?",
                                createdAt.plusHours(1),
                                1,
                            )
                        }
                        assertEquals(1, update.get(5, TimeUnit.SECONDS))
                        return counts
                    }
                }
                val reader = proxy(service(repository), DataSourceTransactionManager(requireNotNull(jdbc.dataSource)))

                val report = reader.operations(adminId = 99, days = 7)
                val row = report.daily.single { it.date == createdAt.toLocalDate() }
                val afterCommit = AdminOperationsPeriod(1, 1, 0, listOf(AdminRevenueAmount("USD", paidAmount)))
                val beforeCommit = AdminOperationsPeriod(1, 0, 0, emptyList())
                val freshReport = service(AdminDashboardReportRepository(jdbc)).operations(adminId = 99, days = 7)

                assertEquals(afterCommit, freshReport.currentPeriod)
                assertTrue(
                    report.currentPeriod == beforeCommit || report.currentPeriod == afterCommit,
                    "report must represent one committed order state, got ${report.currentPeriod}",
                )
                assertEquals(report.currentPeriod.paidOrders, row.paidOrders)
                assertEquals(report.currentPeriod.revenue, row.revenue)
            } finally {
                writer.shutdownNow()
            }
        }
    }

    @Test
    fun `summary keeps status counts in one snapshot across JPA and JDBC reads`() {
        withDatabase("UTC") { jdbc ->
            insertOrder(jdbc, 1, from.atOffset(ZoneOffset.UTC), "USD", paidAmount, paidAt = null)
            val factory = LocalContainerEntityManagerFactoryBean().apply {
                dataSource = requireNotNull(jdbc.dataSource)
                jpaVendorAdapter = HibernateJpaVendorAdapter()
                setManagedTypes(PersistenceManagedTypes.of())
                afterPropertiesSet()
            }
            val writer = Executors.newSingleThreadExecutor()
            try {
                val entityManagerFactory = requireNotNull(factory.`object`)
                val entityManager = SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory)
                val orders = mock(OrderRepository::class.java)
                `when`(orders.countByStatus(OrderStatus.PENDING_PAYMENT)).thenAnswer {
                    val pending = entityManager.createNativeQuery(
                        "SELECT COUNT(*) FROM orders WHERE status = 'PENDING_PAYMENT'",
                    ).singleResult as Number
                    val update = writer.submit<Int> {
                        jdbc.update(
                            "UPDATE orders SET status = 'PAID', paid_at = CURRENT_TIMESTAMP WHERE id = 1",
                        )
                    }
                    assertEquals(1, update.get(5, TimeUnit.SECONDS))
                    pending.toLong()
                }
                `when`(orders.countByStatus(OrderStatus.PAID)).thenAnswer {
                    jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'PAID'", Long::class.javaObjectType)
                }
                val reader = proxy(
                    service(AdminDashboardReportRepository(jdbc), orders),
                    JpaTransactionManager(entityManagerFactory),
                )

                val summary = reader.summary(adminId = 99, lowStockThreshold = 1)

                assertEquals(1L, summary.pendingPaymentOrders)
                assertEquals(0L, summary.paidOrders)
                assertEquals(
                    1L,
                    jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'PAID'", Long::class.javaObjectType),
                )
            } finally {
                writer.shutdownNow()
                factory.destroy()
            }
        }
    }

    private fun proxy(service: AdminDashboardService, transactionManager: PlatformTransactionManager): AdminDashboardService =
        ProxyFactory(service).apply {
            addAdvice(TransactionInterceptor().apply {
                setTransactionManager(transactionManager)
                setTransactionAttributeSource(AnnotationTransactionAttributeSource())
            })
        }.proxy as AdminDashboardService

    private fun withDatabase(sessionZone: String, run: (JdbcTemplate) -> Unit) {
        val dataSource = DriverManagerDataSource(
            "jdbc:h2:mem:dashboard-r2-${UUID.randomUUID()};MODE=PostgreSQL;INIT=SET TIME ZONE '$sessionZone'",
            "sa",
            "",
        )
        dataSource.connection.use {
            val jdbc = JdbcTemplate(dataSource).apply { queryTimeout = 5 }
            jdbc.execute(
                """
                CREATE TABLE orders (
                    id BIGINT PRIMARY KEY,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    paid_at TIMESTAMP WITH TIME ZONE,
                    status VARCHAR(24) NOT NULL,
                    total_amount NUMERIC(12, 2) NOT NULL,
                    currency VARCHAR(3) NOT NULL
                )
                """.trimIndent(),
            )
            jdbc.execute(
                """
                CREATE TABLE users (
                    created_at TIMESTAMP WITHOUT TIME ZONE NOT NULL,
                    role VARCHAR(20) NOT NULL,
                    status VARCHAR(20) NOT NULL
                )
                """.trimIndent(),
            )
            run(jdbc)
        }
    }

    private fun insertOrder(
        jdbc: JdbcTemplate,
        id: Long,
        createdAt: OffsetDateTime,
        currency: String,
        amount: BigDecimal,
        paidAt: OffsetDateTime? = createdAt.plusHours(1),
    ) {
        jdbc.update(
            "INSERT INTO orders (id, created_at, paid_at, status, total_amount, currency) VALUES (?, ?, ?, ?, ?, ?)",
            id,
            createdAt,
            paidAt,
            if (paidAt == null) "PENDING_PAYMENT" else "PAID",
            amount,
            currency,
        )
    }

    private fun service(
        repository: AdminDashboardReportRepository,
        orders: OrderRepository = mock(OrderRepository::class.java),
    ) = AdminDashboardServiceImpl(
        orders,
        mock(ShipmentRepository::class.java),
        mock(SupportTicketRepository::class.java),
        mock(ProductRepository::class.java),
        mock(ProductVariantRepository::class.java),
        repository,
        mock(AdminAccessService::class.java),
    )
}
