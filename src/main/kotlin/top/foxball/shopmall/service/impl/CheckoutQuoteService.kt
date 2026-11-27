package top.foxball.shopmall.service.impl

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.service.CheckoutAmounts
import top.foxball.shopmall.service.CheckoutCurrency
import top.foxball.shopmall.service.CheckoutQuote
import top.foxball.shopmall.service.CheckoutQuoteItem
import top.foxball.shopmall.service.CheckoutVariantOptions
import top.foxball.shopmall.service.OrderLineCommand
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.service.payMent.stripe.StripeUsdAmount
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.HexFormat
import java.util.UUID

internal class CheckoutQuoteConflictException :
    BusinessException(HttpStatus.CONFLICT, "结账报价已失效或不再适用，请刷新报价并重新确认")

internal class CheckoutShippingPolicyMissingException :
    BusinessException(HttpStatus.BAD_REQUEST, "该目的地暂无配送政策")

internal class CheckoutShippingDestinationUnsupportedException :
    BusinessException(HttpStatus.BAD_REQUEST, "暂不支持向此国家或地区配送")

internal class CheckoutAmountOutOfRangeException(currency: CheckoutCurrency) :
    BusinessException(HttpStatus.CONFLICT, "${currency.name} 结账金额超出允许范围")

internal data class CheckoutPricedLine(
    val variantId: Long,
    val quantity: Int,
    val sourceUsdPrice: BigDecimal,
    val unitPrice: BigDecimal,
    val lineTotal: BigDecimal,
)

internal data class CheckoutPricing(
    val currency: CheckoutCurrency,
    val fxRate: BigDecimal?,
    val lines: List<CheckoutPricedLine>,
    val shippingFeeUsd: BigDecimal,
    val amounts: CheckoutAmounts,
) {
    companion object {
        private val zeroMoney = BigDecimal("0.00")
        private val minAlipayTotal = BigDecimal("0.01")
        private val maxAlipayTotal = BigDecimal("100000000.00")
        private val maxStoredAmount = BigDecimal("9999999999.99")

        fun calculate(
            currency: CheckoutCurrency,
            fxRate: BigDecimal?,
            lines: List<OrderLineCommand>,
            sourcePrices: Map<Long, BigDecimal>,
            feeForUsdSubtotal: (BigDecimal) -> BigDecimal = { BigDecimal.ZERO },
        ): CheckoutPricing {
            val totalRange = when (currency) {
                CheckoutCurrency.USD -> zeroMoney..maxStoredAmount
                CheckoutCurrency.CNY -> minAlipayTotal..maxAlipayTotal
            }
            val lineAmountRange = zeroMoney..totalRange.endInclusive
            val pricedLines = lines.map { line ->
                val sourcePrice = try {
                    sourcePrices.getValue(line.variantId).setScale(2, RoundingMode.UNNECESSARY)
                } catch (_: ArithmeticException) {
                    throw CheckoutAmountOutOfRangeException(currency)
                }
                if (sourcePrice.signum() < 0) throw CheckoutAmountOutOfRangeException(currency)
                val unitPrice = convertUsd(sourcePrice, fxRate)
                val lineTotal = unitPrice.multiply(BigDecimal.valueOf(line.quantity.toLong()))
                if (unitPrice !in lineAmountRange || lineTotal !in lineAmountRange) {
                    throw CheckoutAmountOutOfRangeException(currency)
                }
                CheckoutPricedLine(line.variantId, line.quantity, sourcePrice, unitPrice, lineTotal)
            }
            val usdSubtotal = pricedLines.fold(zeroMoney) { total, line ->
                total + line.sourceUsdPrice.multiply(BigDecimal.valueOf(line.quantity.toLong()))
            }
            val shippingFeeUsd = feeForUsdSubtotal(usdSubtotal).setScale(2, RoundingMode.UNNECESSARY)
            val shippingFee = convertUsd(shippingFeeUsd, fxRate)
            val subtotal = pricedLines.fold(zeroMoney) { total, line -> total + line.lineTotal }
            val amounts = CheckoutAmounts(subtotal, shippingFee, zeroMoney, zeroMoney, subtotal + shippingFee)
            if (amounts.totalAmount !in totalRange ||
                (currency == CheckoutCurrency.USD && !StripeUsdAmount.meetsMinimum(amounts.totalAmount))
            ) {
                throw CheckoutAmountOutOfRangeException(currency)
            }
            return CheckoutPricing(currency, fxRate, pricedLines, shippingFeeUsd, amounts)
        }

        private fun convertUsd(amount: BigDecimal, fxRate: BigDecimal?): BigDecimal =
            fxRate?.let { amount.multiply(it).setScale(2, RoundingMode.HALF_UP) } ?: amount
    }
}

@Service
class CheckoutQuoteService(
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
    private val alipayProperties: AlipayProperties,
) {
    internal fun alipayRate(mobile: Boolean): BigDecimal? =
        alipayProperties.usdToCnyRate?.stripTrailingZeros()?.takeIf {
            alipayProperties.enabled && alipayProperties.checkoutEnabled &&
                (!mobile || alipayProperties.wapEnabled) && it.signum() > 0 &&
                it.scale() <= FX_SCALE && it < MAX_FX_RATE_EXCLUSIVE
        }

    internal fun issue(
        customerId: Long,
        addressId: UUID,
        address: OrderShippingAddress,
        mobile: Boolean,
        pricing: CheckoutPricing,
        availableOptions: List<CheckoutCurrency>,
        variantOptions: Map<Long, CheckoutVariantOptions>,
        shippingPolicyFingerprint: String = "",
    ): CheckoutQuote {
        val quoteId = UUID.randomUUID()
        val expiresAt = LocalDateTime.ofInstant(clock.instant().plus(QUOTE_TTL), ZoneOffset.UTC)
        val expiry = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(expiresAt)
        val fingerprint = fingerprint(addressId, address, pricing, variantOptions)
        val storedShippingFeeUsd = pricing.shippingFeeUsd.setScale(2, RoundingMode.UNNECESSARY)
        val stored = "$QUOTE_FORMAT|$expiry|$mobile|${storedShippingFeeUsd.toPlainString()}|$shippingPolicyFingerprint|$fingerprint"
        redis.opsForValue().set(redisKey(customerId, quoteId), stored, QUOTE_TTL)
        return CheckoutQuote(
            quoteId, pricing.currency, pricing.amounts, expiresAt, availableOptions,
            pricing.lines.map {
                CheckoutQuoteItem(it.variantId, it.quantity, it.unitPrice, it.lineTotal, variantOptions.getValue(it.variantId))
            },
        )
    }

    internal fun validate(
        customerId: Long,
        quoteId: UUID,
        addressId: UUID,
        address: OrderShippingAddress,
        currency: CheckoutCurrency,
        lines: List<OrderLineCommand>,
        sourcePrices: Map<Long, BigDecimal>,
        variantOptions: Map<Long, CheckoutVariantOptions>,
        shippingPolicyFingerprint: String = "",
    ): CheckoutPricing {
        val serialized = redis.opsForValue().get(redisKey(customerId, quoteId)) ?: throw CheckoutQuoteConflictException()
        val fields = serialized.split('|', limit = 6)
        if (fields.size != 6 || fields[0] != QUOTE_FORMAT) throw CheckoutQuoteConflictException()
        val expiry = fields[1]
        val mobile = fields[2]
        val storedShippingFeeUsd = fields[3]
        val storedPolicyFingerprint = fields[4]
        val storedFingerprint = fields[5]
        if (storedPolicyFingerprint != shippingPolicyFingerprint) throw CheckoutQuoteConflictException()
        val expiresAt = try {
            LocalDateTime.parse(expiry, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC)
        } catch (_: DateTimeParseException) {
            throw CheckoutQuoteConflictException()
        }
        if (!clock.instant().isBefore(expiresAt)) throw CheckoutQuoteConflictException()
        val isMobile = mobile.toBooleanStrictOrNull() ?: throw CheckoutQuoteConflictException()
        val shippingFeeUsd = runCatching { BigDecimal(storedShippingFeeUsd) }.getOrNull()?.takeIf {
            it.scale() <= 2 && it.precision() <= 12 && it.signum() >= 0
        }?.setScale(2) ?: throw CheckoutQuoteConflictException()
        val fxRate = if (currency == CheckoutCurrency.CNY) {
            alipayRate(isMobile) ?: throw CheckoutQuoteConflictException()
        } else {
            null
        }
        val pricing = try {
            // Keep the issued shipping amount while revalidating the address, catalog and FX terms.
            CheckoutPricing.calculate(currency, fxRate, lines, sourcePrices) { shippingFeeUsd }
        } catch (_: CheckoutAmountOutOfRangeException) {
            throw CheckoutQuoteConflictException()
        }
        if (storedFingerprint != fingerprint(addressId, address, pricing, variantOptions)) throw CheckoutQuoteConflictException()
        return pricing
    }

    private fun fingerprint(
        addressId: UUID,
        address: OrderShippingAddress,
        pricing: CheckoutPricing,
        variantOptions: Map<Long, CheckoutVariantOptions>,
    ): String {
        val pricedOptions = pricing.lines.map { line ->
            val options = variantOptions.getValue(line.variantId)
            options.copy(attributes = options.attributes.toSortedMap())
        }
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(
                objectMapper.writeValueAsBytes(listOf(addressId, address, pricing.currency.paymentProvider, pricing, pricedOptions)),
            ),
        )
    }

    private fun redisKey(customerId: Long, quoteId: UUID): String = "order:quote:$customerId:$quoteId"

    private companion object {
        const val QUOTE_FORMAT = "shipping-v1"
        const val FX_SCALE = 8
        val MAX_FX_RATE_EXCLUSIVE = BigDecimal("1000000000000")
        val QUOTE_TTL: Duration = Duration.ofMinutes(5)
    }
}
