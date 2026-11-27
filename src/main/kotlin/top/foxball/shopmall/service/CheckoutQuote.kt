package top.foxball.shopmall.service

import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.UUID

enum class CheckoutCurrency(val paymentProvider: String) {
    USD("stripe"),
    CNY("alipay"),
}

data class CheckoutAmounts(
    val itemsSubtotal: BigDecimal,
    val shippingFee: BigDecimal,
    val taxAmount: BigDecimal,
    val discountAmount: BigDecimal,
    val totalAmount: BigDecimal,
)

data class CheckoutQuoteItem(
    val variantId: Long,
    val quantity: Int,
    val unitPrice: BigDecimal,
    val lineTotal: BigDecimal,
    val options: CheckoutVariantOptions,
)

data class CheckoutVariantOptions(
    val sku: String,
    val color: String,
    val size: String?,
    val attributes: Map<String, String>,
)

data class CheckoutShippingPolicy(
    val currency: String = "USD",
    val method: String = "standard",
    val fee: BigDecimal = BigDecimal("6.00"),
    val freeShippingThreshold: BigDecimal = BigDecimal("79.00"),
    val minBusinessDays: Int = 3,
    val maxBusinessDays: Int = 5,
)

data class CheckoutQuote(
    val quoteId: UUID,
    val currency: CheckoutCurrency,
    val amounts: CheckoutAmounts,
    val expiresAt: LocalDateTime,
    val availableOptions: List<CheckoutCurrency>,
    val items: List<CheckoutQuoteItem>,
    val shippingMethod: String = "standard",
    val shippingPolicy: CheckoutShippingPolicy = CheckoutShippingPolicy(),
)
