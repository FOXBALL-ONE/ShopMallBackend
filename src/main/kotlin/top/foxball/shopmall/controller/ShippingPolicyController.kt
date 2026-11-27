package top.foxball.shopmall.controller

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.config.ShippingPolicy
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
@RestController
class ShippingPolicyController(
    private val policy: ShippingPolicy,
    private val builder: ResponseBuilder,
) {
    @GetMapping("/api/shipping/policy")
    fun shippingPolicy(): ResponseEntity<Response> {
        data class PolicyData(
            val currency: String,
            val method: String,
            val fee: java.math.BigDecimal,
            @param:JsonProperty("free_shipping_threshold") val freeShippingThreshold: java.math.BigDecimal,
            @param:JsonProperty("min_business_days") val minBusinessDays: Int,
            @param:JsonProperty("max_business_days") val maxBusinessDays: Int,
        )

        data class Response(
            @param:JsonProperty("eligible_destinations") val eligibleDestinations: List<String>,
            @param:JsonProperty("missing_destinations") val missingDestinations: List<String>,
            val policies: Map<String, PolicyData>,
        )

        val rs = Response(
            eligibleDestinations = policy.eligibleDestinations.sorted(),
            missingDestinations = policy.missingDestinations,
            policies = policy.normalizedPolicies.toSortedMap().mapValues { (_, value) ->
                PolicyData(
                    currency = value.currency,
                    method = value.method,
                    fee = value.fee,
                    freeShippingThreshold = value.freeShippingThreshold,
                    minBusinessDays = value.minBusinessDays,
                    maxBusinessDays = value.maxBusinessDays,
                )
            },
        )
        return builder.ok().data(rs).build()
    }
}
