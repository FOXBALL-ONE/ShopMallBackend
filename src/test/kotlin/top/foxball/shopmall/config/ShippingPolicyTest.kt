package top.foxball.shopmall.config

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals

class ShippingPolicyTest {
    private val policy = ShippingPolicy()

    @Test
    fun `US aliases resolve to the configured policy destination`() {
        assertEquals(
            ShippingPolicy.DestinationResolution(
                "US",
                ShippingPolicy.DestinationStatus.SUPPORTED,
                ShippingPolicy.CountryPolicy(),
            ),
            policy.resolveDestination("United States"),
        )
        assertEquals(BigDecimal("6.00"), policy.feeForSubtotal("US", BigDecimal("78.99")))
        assertEquals(BigDecimal("0.00"), policy.feeForSubtotal("US", BigDecimal("79.00")))
    }

    @Test
    fun `valid country without an explicit policy differs from an outside-market code`() {
        assertEquals(
            ShippingPolicy.DestinationStatus.MISSING_POLICY,
            policy.resolveDestination("CA").status,
        )
        assertEquals(
            ShippingPolicy.DestinationStatus.OUTSIDE_MARKET,
            policy.resolveDestination("ZZ").status,
        )
    }

    @Test
    fun `configured countries keep independent policy values`() {
        val configured = ShippingPolicy(
            policies = mapOf(
                "US" to ShippingPolicy.CountryPolicy(fee = BigDecimal("6.00")),
                "CA" to ShippingPolicy.CountryPolicy(
                    fee = BigDecimal("12.00"),
                    freeShippingThreshold = BigDecimal("120.00"),
                    minBusinessDays = 5,
                    maxBusinessDays = 8,
                ),
            ),
        )

        assertEquals(ShippingPolicy.DestinationStatus.SUPPORTED, configured.resolveDestination("CA").status)
        assertEquals(BigDecimal("12.00"), configured.resolveDestination("CA").policy?.fee)
        assertEquals(BigDecimal("6.00"), configured.resolveDestination("US").policy?.fee)
        assertEquals(listOf("US", "CA").sorted(), configured.eligibleDestinations)
    }
}
