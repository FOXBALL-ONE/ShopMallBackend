package top.foxball.shopmall.service.payment

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.*
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.*
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentRefund
import top.foxball.shopmall.service.payMent.PaymentRefundStatus
import java.math.BigDecimal
import java.time.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(SettlementService::class, AdminAccessService::class, SettlementIntegrationTest.Configuration::class)
class SettlementIntegrationTest @Autowired constructor(
    private val service: SettlementService,
    private val users: UserRepository,
    private val orders: OrderRepository,
    private val outbox: OutboxEventRepository,
    manager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(manager)

    @Test
    fun `UTC period totals span pages currencies and refunds while resolutions close only the selected batch`() {
        val day = LocalDate.of(2025, 6, 4)
        val actor = user(Role.ADMIN)
        val amount = BigDecimal("12.00")
        val paid = order("stripe", day.atStartOfDay(), amount)
        val other = order("stripe", day.atTime(23, 59, 59), amount)
        order("stripe", day.plusDays(1).atStartOfDay(), amount)
        order("alipay", day.atTime(12, 0), amount)
        val csv = buildString {
            appendLine(SettlementService.HEADER)
            appendLine("$day,PAYMENT,${paid.paymentIntentId},,USD,12,1,11")
            repeat(50) { appendLine("$day,PAYMENT,channel_only_$it,,CNY,2,0.10,1.90") }
            appendLine("$day,REFUND,pi_unmatched,re_unmatched,USD,-2,-0.10,-1.90")
            appendLine("$day,PAYMENT,${paid.paymentIntentId},,USD,12.00,1.00,11.00")
        }
        val id = service.importStatement(actor, "stripe", day, csv)
        assertEquals(id, service.importStatement(actor, "stripe", day, csv))
        val batch = service.history("stripe", day).single()
        assertEquals(53, batch.transactionCount)
        val usd = batch.totals.single { it.currency == "USD" }
        assertEquals(0, usd.localReceipts.compareTo(BigDecimal("24")))
        assertEquals(0, usd.channelRefunds.compareTo(BigDecimal("2")))
        assertEquals(0, usd.fees.compareTo(BigDecimal("0.90")))
        assertEquals(0, usd.net.compareTo(BigDecimal("9.10")))
        val cny = batch.totals.single { it.currency == "CNY" }
        assertEquals(0, cny.channelReceipts.compareTo(BigDecimal("100")))
        assertEquals(0, cny.net.compareTo(BigDecimal("95")))
        val differences = service.lines(id, 0, true) + service.lines(id, 1, true)
        assertEquals(52, differences.size)
        assertTrue(differences.any { it.orderNo == other.orderNo && it.difference == "LOCAL_ONLY" })
        assertEquals(52L, service.outstanding(id))
        for (line in differences) service.resolve(actor, line.id!!, "已逐笔核查渠道账单")
        assertEquals(0L, service.outstanding(id))
        assertEquals(52, service.history("stripe", day).single().differenceCount)
        val resolved = service.lines(id, 1, true).first()
        assertEquals(actor, resolved.resolvedBy)
        assertNotNull(resolved.resolvedAt)
        assertEquals("已逐笔核查渠道账单", resolved.resolution)
        service.resolve(actor, resolved.id!!, resolved.resolution!!)
        assertFailsWith<ParamErrorException> { service.resolve(actor, resolved.id!!, "覆盖先前的记录") }
    }

    @Test
    fun `confirmed refund evidence survives retention and old unattributed balance is an explicit difference`() {
        val actor = user(Role.ADMIN)
        val order = order("alipay", LocalDateTime.now(ZoneOffset.UTC), BigDecimal("20.00"))
        val ref = order.alipayTradeNo!!
        val notice = PaymentRefundNotice(order.id!!, null,
            PaymentRefund("refund1", ref, PaymentAmount(BigDecimal("4.00"), "CNY"), PaymentRefundStatus.SUCCEEDED),
            null, LocalDateTime.now(ZoneOffset.UTC), null, null, "alipay")
        val event = outbox.saveAndFlush(OutboxEvent(aggregateType = "ORDER", aggregateId = order.id!!,
            eventType = "REFUND_CONFIRMED", payload = PaymentRefundNoticeCodec.encode(notice),
            status = OutboxEvent.Status.ACKNOWLEDGED, acknowledgedAt = Instant.EPOCH))
        val day = event.createdAt!!.atOffset(ZoneOffset.UTC).toLocalDate()
        order.refundedAmount = BigDecimal("7.00")
        order.refundedAt = day.atTime(11, 0)
        orders.saveAndFlush(order)
        val sqlDay = day.toString()
        val statement = listOf(SettlementService.HEADER,
            "$sqlDay,PAYMENT,$ref,,USD,19,1,17", "$sqlDay,REFUND,$ref,refund1,CNY,-4,-0.2,-3.8").joinToString("\n")
        val id = service.importStatement(actor, "alipay", day, statement)
        transactions.executeWithoutResult { outbox.deleteAcknowledgedBefore(OutboxEvent.Status.ACKNOWLEDGED, Instant.now().plusSeconds(86400)) }
        assertTrue(outbox.existsById(event.id!!))
        assertEquals(id, service.importStatement(actor, "alipay", day, statement))
        val rows = service.lines(id, 0, false).filter { it.orderNo == order.orderNo }
        assertEquals("", rows.single { it.refundRef == "refund1" }.difference)
        assertEquals(setOf("AMOUNT", "CURRENCY", "NET"), rows.single { it.kind == "PAYMENT" }.difference.split(',').toSet())
        val unknown = rows.single { it.difference.contains("LOCAL_UNVERIFIED") }
        assertEquals(BigDecimal("-3.00"), unknown.localGross)
    }

    @Test
    fun `undated legacy refund balance is listed for review without assigning money to the payment day`() {
        val day = LocalDate.of(2023, 4, 19)
        val actor = user(Role.ADMIN)
        val order = order("alipay", day.atTime(11, 0), BigDecimal("15.00"))
        order.refundedAmount = BigDecimal("5.00")
        orders.saveAndFlush(order)
        val batch = service.importStatement(actor, "alipay", day, SettlementService.HEADER)
        val unknown = service.lines(batch, 0, true).single { it.kind == "REFUND" }
        assertTrue(unknown.difference.contains("LOCAL_UNVERIFIED"))
        assertNull(unknown.localGross)
        assertEquals(0, service.history("alipay", day).single().totals.single().localRefunds.signum())
    }

    @Test
    fun `parallel imports share one snapshot and racing dispositions preserve one audit author`() {
        val day = LocalDate.of(2025, 7, 1)
        val admins = listOf(user(Role.ADMIN), user(Role.ADMIN))
        val customer = user(Role.CUSTOMER)
        val statement = SettlementService.HEADER + "\n$day,PAYMENT,pi_only,,USD,10,1,9"
        assertFailsWith<ForbiddenException> { service.importStatement(customer, "stripe", day, statement) }
        assertFailsWith<ParamErrorException> {
            service.importStatement(admins.first(), "stripe", day, statement + "\n$day,PAYMENT,pi_only,,USD,11,1,10")
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val start = CountDownLatch(1)
            val imports = admins.map { actor -> pool.submit<String> {
                start.await()
                service.importStatement(actor, "stripe", day, statement)
            } }
            start.countDown()
            val id = imports.map { it.get(20, TimeUnit.SECONDS) }.distinct().single()
            assertEquals(1, service.history("stripe", day).size)
            val line = service.lines(id, 0, true).single().id!!
            assertFailsWith<ForbiddenException> { service.resolve(customer, line, "此账号无权处置") }
            val race = CountDownLatch(1)
            val attempts = admins.map { actor -> pool.submit<Boolean> {
                race.await()
                try {
                    service.resolve(actor, line, "渠道核实编号 $actor")
                    true
                } catch (_: ParamErrorException) { false }
            } }
            race.countDown()
            assertEquals(1, attempts.count { it.get(20, TimeUnit.SECONDS) })
            val final = service.lines(id, 0, true).single()
            assertEquals("渠道核实编号 ${final.resolvedBy}", final.resolution)
            assertEquals(0L, service.outstanding(id))
        }
    }

    private fun user(role: Role): Long {
        val name = "s-" + UUID.randomUUID().toString().take(14)
        return users.saveAndFlush(User(username = name, email = "$name@example.invalid", password = "fixture", role = role)).id!!
    }

    private fun order(provider: String, paid: LocalDateTime, amount: BigDecimal): OrderEntity {
        val key = UUID.randomUUID().toString().take(16)
        return orders.saveAndFlush(OrderEntity(orderNo = "s-$key", customerId = 91, status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PAID, paidAt = paid.toInstant(ZoneOffset.UTC), totalAmount = amount,
            paymentProvider = provider, currency = if (provider == "alipay") "CNY" else "USD",
            alipayTradeNo = key.takeIf { provider == "alipay" }, paymentIntentId = "pi_$key".takeIf { provider == "stripe" },
            shippingAddress = OrderShippingAddress(name = "Settlement", phone = "+" + "1".repeat(11), country = "US", city = "Test", address1 = "Test")))
    }

    @TestConfiguration
    class Configuration {
        @Bean fun clock(): Clock = Clock.systemUTC()
    }
}
