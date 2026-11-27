package top.foxball.shopmall.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import top.foxball.shopmall.service.CheckoutCurrency
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

@ConfigurationProperties("shopmall.shipping")
data class ShippingPolicy(
    val policies: Map<String, CountryPolicy> = mapOf("US" to CountryPolicy()),
) {
    data class CountryPolicy(
        val currency: String = CheckoutCurrency.USD.name,
        val method: String = "standard",
        val fee: BigDecimal = BigDecimal("6.00"),
        val freeShippingThreshold: BigDecimal = BigDecimal("79.00"),
        val minBusinessDays: Int = 3,
        val maxBusinessDays: Int = 5,
    ) {
        init {
            require(currency == CheckoutCurrency.USD.name) {
                "Shipping policy currency must be USD"
            }
            require(method == "standard") {
                "Shipping policy method must be standard"
            }
            require(fee.isUsdAmount() && freeShippingThreshold.isUsdAmount()) {
                "Shipping fee and free shipping threshold must be between 0 and 9999999999.99 USD with at most two decimal places"
            }
            require(minBusinessDays > 0 && maxBusinessDays >= minBusinessDays) {
                "Shipping business days must form a positive, ordered range"
            }
        }

        private fun BigDecimal.isUsdAmount(): Boolean =
            this in BigDecimal.ZERO..MAX_USD_AMOUNT && stripTrailingZeros().scale() <= 2
    }

    enum class DestinationStatus { SUPPORTED, MISSING_POLICY, OUTSIDE_MARKET }

    data class DestinationResolution(
        val code: String,
        val status: DestinationStatus,
        val policy: CountryPolicy? = null,
    )

    val normalizedPolicies: Map<String, CountryPolicy> = policies.mapKeys { it.key.uppercase(Locale.ROOT) }
    val eligibleDestinations: List<String> get() = normalizedPolicies.keys.sorted()
    val missingDestinations: List<String>
        get() = STOREFRONT_DESTINATIONS.filterNot(normalizedPolicies::containsKey)

    init {
        require(normalizedPolicies.isNotEmpty()) { "At least one shipping policy must be configured" }
        require(normalizedPolicies.keys.all(ISO_COUNTRY_CODES::contains)) {
            "Shipping policy destinations must be uppercase ISO 3166-1 alpha-2 country codes"
        }
    }

    fun resolveDestination(country: String): DestinationResolution {
        val code = when (val normalized = country.trim().uppercase(Locale.ROOT)) {
            "USA", "UNITED STATES", "UNITED STATES OF AMERICA" -> "US"
            else -> normalized
        }
        val policy = normalizedPolicies[code]
        val status = when {
            policy != null -> DestinationStatus.SUPPORTED
            code in STOREFRONT_DESTINATIONS -> DestinationStatus.MISSING_POLICY
            else -> DestinationStatus.OUTSIDE_MARKET
        }
        return DestinationResolution(code, status, policy)
    }

    fun fingerprint(country: String): String {
        val policy = normalizedPolicies.getValue(country)
        val value = listOf(
            country,
            policy.currency,
            policy.method,
            policy.fee,
            policy.freeShippingThreshold,
            policy.minBusinessDays,
            policy.maxBusinessDays,
        ).joinToString("|")
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8)),
        )
    }

    fun feeForSubtotal(country: String, usdSubtotal: BigDecimal): BigDecimal {
        val policy = normalizedPolicies.getValue(country)
        return if (usdSubtotal >= policy.freeShippingThreshold) BigDecimal("0.00") else policy.fee.setScale(2)
    }

    private companion object {
        val ISO_COUNTRY_CODES = Locale.getISOCountries().toSet()
        val STOREFRONT_DESTINATIONS = listOf("US", "CA", "GB", "AU", "CN", "JP", "KR", "SG", "DE", "FR")
        val MAX_USD_AMOUNT = BigDecimal("9999999999.99")
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ShippingPolicy::class)
class ShippingPolicyConfiguration
