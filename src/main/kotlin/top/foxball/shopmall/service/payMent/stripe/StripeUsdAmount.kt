package top.foxball.shopmall.service.payMent.stripe

import java.math.BigDecimal

internal object StripeUsdAmount {
    private val minimum = BigDecimal("0.50")

    fun meetsMinimum(total: BigDecimal): Boolean = total >= minimum
}
