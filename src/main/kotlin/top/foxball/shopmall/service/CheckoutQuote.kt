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
)

data class CheckoutQuote(
    val quoteId: UUID,
    val currency: CheckoutCurrency,
    val amounts: CheckoutAmounts,
    val expiresAt: LocalDateTime,
    val availableOptions: List<CheckoutCurrency>,
    val items: List<CheckoutQuoteItem>,
)
