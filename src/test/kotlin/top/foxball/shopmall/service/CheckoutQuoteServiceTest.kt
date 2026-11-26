package top.foxball.shopmall.service

import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.http.HttpStatus
import tools.jackson.databind.ObjectMapper
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.service.impl.CheckoutAmountOutOfRangeException
import top.foxball.shopmall.service.impl.CheckoutPricing
import top.foxball.shopmall.service.impl.CheckoutQuoteConflictException
import top.foxball.shopmall.service.impl.CheckoutQuoteService
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CheckoutQuoteServiceTest {
    private val entries = mutableMapOf<String, String>()
    private var now = Instant.parse("2026-11-22T03:00:00Z")
    private val clock = mock(Clock::class.java)
    private val properties = AlipayProperties().apply {
        enabled = true
        checkoutEnabled = true
        wapEnabled = true
        usdToCnyRateText = "7.0150"
    }
    private val service: CheckoutQuoteService
    private val addressId = UUID.randomUUID()
    private val address = OrderShippingAddress(country = "US", city = "Seattle", address1 = "1 Market Street")
    private val lines = listOf(OrderLineCommand(10, 3), OrderLineCommand(20, 2))
    private val prices = mapOf(10L to BigDecimal("1.00"), 20L to BigDecimal("2.50"))

    init {
        `when`(clock.zone).thenReturn(ZoneOffset.ofHours(8))
        `when`(clock.instant()).thenAnswer { now }
        val redis = mock(StringRedisTemplate::class.java)
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.get(anyString())).thenAnswer { entries[it.getArgument<String>(0)] }
        org.mockito.Mockito.doAnswer {
            entries[it.getArgument<String>(0)] = it.getArgument(1)
            null
        }.`when`(values).set(anyString(), anyString(), eq(Duration.ofMinutes(5)))
        service = CheckoutQuoteService(redis, clock, ObjectMapper(), properties)
    }

    @Test
    fun `CNY rounds each unit before totaling multiple quantities`() {
        val pricing = CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, prices)
        val quote = issue(pricing)

        assertEquals(listOf(BigDecimal("7.02"), BigDecimal("17.54")), pricing.lines.map { it.unitPrice })
        assertEquals(listOf(BigDecimal("21.06"), BigDecimal("35.08")), pricing.lines.map { it.lineTotal })
        assertEquals(
            listOf(
                CheckoutQuoteItem(10, 3, BigDecimal("7.02"), BigDecimal("21.06")),
                CheckoutQuoteItem(20, 2, BigDecimal("17.54"), BigDecimal("35.08")),
            ),
            quote.items,
        )
        assertEquals(BigDecimal("56.14"), quote.amounts.totalAmount)
        assertEquals(LocalDateTime.parse("2026-11-22T03:05:00"), quote.expiresAt)
        assertEquals(pricing, service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices))
        assertEquals(
            BigDecimal("8.00"),
            CheckoutPricing.calculate(CheckoutCurrency.USD, null, lines, prices).amounts.totalAmount,
        )
    }

    @Test
    fun `quote validates customer address items currency and expiry before pricing can be used`() {
        val quote = issue(CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, prices))
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(8, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
        }
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, UUID.randomUUID(), address, CheckoutCurrency.CNY, lines, prices)
        }
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address.copy(city = "Portland"), CheckoutCurrency.CNY, lines, prices)
        }
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines.dropLast(1), prices)
        }
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.USD, lines, prices)
        }
        now = now.plus(Duration.ofMinutes(5))
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
        }
    }

    @Test
    fun `source price changes invalidate quotes even when rounded totals match`() {
        properties.usdToCnyRateText = "0.1"
        val pricing = CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, prices)
        val quote = issue(pricing)
        val newPrices = prices + (10L to BigDecimal("1.01"))
        val repriced = CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, newPrices)

        assertEquals(pricing.amounts, repriced.amounts)
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, newPrices)
        }
    }

    @Test
    fun `unreadable expiry or device data is treated as a stale quote`() {
        val quote = issue(CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, prices))
        val key = entries.keys.single()
        val fingerprint = entries.getValue(key).substringAfterLast('|')
        for (value in listOf("invalid", "invalid|false|$fingerprint", "${quote.expiresAt}|unknown|$fingerprint")) {
            entries[key] = value
            assertFailsWith<CheckoutQuoteConflictException> {
                service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
            }
        }
    }

    @Test
    fun `changed rate or mobile capability invalidates CNY quote`() {
        val quote = issue(
            CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(true), lines, prices),
            mobile = true,
        )
        properties.usdToCnyRateText = "7.0150000"
        assertEquals(
            quote.amounts,
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices).amounts,
        )
        properties.usdToCnyRateText = "7.015001"
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
        }
        properties.usdToCnyRateText = "7.0150"
        properties.wapEnabled = false
        assertFailsWith<CheckoutQuoteConflictException> {
            service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
        }
        assertEquals(BigDecimal("7.015"), service.alipayRate(false))
        properties.checkoutEnabled = false
        assertNull(service.alipayRate(false))
        properties.checkoutEnabled = true
        properties.usdToCnyRateText = "7.000000001"
        assertNull(service.alipayRate(false))
    }

    @Test
    fun `missing or invalid rate invalidates CNY without affecting USD quotes`() {
        val cny = issue(CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, prices))
        for (rate in listOf("", "invalid")) {
            properties.usdToCnyRateText = rate
            assertNull(service.alipayRate(false))
            assertFailsWith<CheckoutQuoteConflictException> {
                service.validate(7, cny.quoteId, addressId, address, CheckoutCurrency.CNY, lines, prices)
            }
            val pricing = CheckoutPricing.calculate(CheckoutCurrency.USD, null, lines, prices)
            val usd = service.issue(7, addressId, address, false, pricing, listOf(CheckoutCurrency.USD))
            assertEquals(listOf(CheckoutCurrency.USD), usd.availableOptions)
            assertEquals(pricing, service.validate(7, usd.quoteId, addressId, address, CheckoutCurrency.USD, lines, prices))
        }
    }

    @Test
    fun `CNY pricing accepts SDK boundaries and rejects amounts outside them`() {
        val single = listOf(OrderLineCommand(10, 1))
        val minimum = CheckoutPricing.calculate(
            CheckoutCurrency.CNY, BigDecimal.ONE, single, mapOf(10L to BigDecimal("0.01")),
        )
        assertEquals(BigDecimal("0.01"), minimum.amounts.totalAmount)
        val maximum = CheckoutPricing.calculate(
            CheckoutCurrency.CNY, BigDecimal("2"), single, mapOf(10L to BigDecimal("50000000.00")),
        )
        assertEquals(BigDecimal("100000000.00"), maximum.amounts.totalAmount)
        val belowMinimum = assertFailsWith<CheckoutAmountOutOfRangeException> {
            CheckoutPricing.calculate(CheckoutCurrency.CNY, BigDecimal("0.01"), single, mapOf(10L to BigDecimal("0.01")))
        }
        assertEquals(HttpStatus.CONFLICT, belowMinimum.status)
        assertFailsWith<CheckoutAmountOutOfRangeException> {
            CheckoutPricing.calculate(
                CheckoutCurrency.CNY, BigDecimal("10"), lines,
                mapOf(10L to BigDecimal("2000000.00"), 20L to BigDecimal("3000000.00")),
            )
        }
    }

    @Test
    fun `Stripe minimum applies to the order total and never to an individual USD item or CNY checkout`() {
        val single = listOf(OrderLineCommand(10, 1))
        val smallPrice = mapOf(10L to BigDecimal("0.25"))
        assertFailsWith<CheckoutAmountOutOfRangeException> {
            CheckoutPricing.calculate(CheckoutCurrency.USD, null, single, mapOf(10L to BigDecimal("0.49")))
        }
        val usd = CheckoutPricing.calculate(CheckoutCurrency.USD, null, listOf(OrderLineCommand(10, 2)), smallPrice)
        assertEquals(BigDecimal("0.50"), usd.amounts.totalAmount)
        val cny = CheckoutPricing.calculate(CheckoutCurrency.CNY, BigDecimal.ONE, single, smallPrice)
        assertEquals(BigDecimal("0.25"), cny.amounts.totalAmount)
    }

    @Test
    fun `CNY quote accepts a line rounded to zero when the payable total meets the minimum`() {
        properties.usdToCnyRateText = "0.10"
        val sourcePrices = mapOf(10L to BigDecimal("0.01"), 20L to BigDecimal("0.10"))
        val pricing = CheckoutPricing.calculate(CheckoutCurrency.CNY, service.alipayRate(false), lines, sourcePrices)

        val quote = issue(pricing)
        assertEquals(
            listOf(
                CheckoutQuoteItem(10, 3, BigDecimal("0.00"), BigDecimal("0.00")),
                CheckoutQuoteItem(20, 2, BigDecimal("0.01"), BigDecimal("0.02")),
            ),
            quote.items,
        )
        assertEquals(BigDecimal("0.02"), quote.amounts.totalAmount)
        assertEquals(pricing, service.validate(7, quote.quoteId, addressId, address, CheckoutCurrency.CNY, lines, sourcePrices))
    }

    @Test
    fun `USD subtotal cannot exceed database precision`() {
        val largeLines = listOf(OrderLineCommand(10, 99), OrderLineCommand(20, 99))
        assertFailsWith<CheckoutAmountOutOfRangeException> {
            CheckoutPricing.calculate(
                CheckoutCurrency.USD, null, largeLines,
                mapOf(10L to BigDecimal("99999999.99"), 20L to BigDecimal("99999999.99")),
            )
        }
    }

    private fun issue(pricing: CheckoutPricing, mobile: Boolean = false): CheckoutQuote =
        service.issue(7, addressId, address, mobile, pricing, CheckoutCurrency.entries)
}
