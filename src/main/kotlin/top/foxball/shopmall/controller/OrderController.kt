package top.foxball.shopmall.controller

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.entity.jdbc.hasRefundHistory
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.service.OrderCheckoutService
import top.foxball.shopmall.service.OrderLineCommand
import top.foxball.shopmall.service.OrderPageQuery
import top.foxball.shopmall.service.OrderService
import top.foxball.shopmall.service.PlaceOrderCommand
import top.foxball.shopmall.service.QuoteOrderCommand
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptScheduleService
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * @folder 订单
 */
@Validated
@RestController
class OrderController(
    private val orderService: OrderService,
    private val orderCheckoutService: OrderCheckoutService,
    private val orderIdempotencyKeyService: OrderIdempotencyKeyService,
    private val autoReceiptScheduleService: OrderAutoReceiptScheduleService,
    private val builder: ResponseBuilder,
) {
    /**
     * @api 申请下单幂等键
     * @description 返回当前用户未消费的幂等键（重复调用返回原键）；距上次下单不足窗口时间时返回 429（UX 预检，权威判定在下单事务内）
     */
    @PostMapping("/api/orders/idempotency-keys")
    fun issueIdempotencyKey(
        @AuthenticationPrincipal userId: Long,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("idempotency_key")
            val idempotencyKey: String,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant,
        )

        val issued = orderIdempotencyKeyService.issue(userId)
        return builder.ok()
            .data(Response(issued.value, issued.expiresAt))
            .build()
    }

    @PostMapping("/api/orders/quote")
    fun quoteOrder(
        @AuthenticationPrincipal userId: Long,
        @RequestParam("variant_ids") @Size(min = 1, max = 10) variantIds: List<Long>,
        @RequestParam("quantities") @Size(min = 1, max = 10) quantities: List<Int>,
        @RequestParam("address_id") addressId: UUID,
        @RequestParam("currency") currency: String,
        @RequestParam("mobile", required = false, defaultValue = "false") mobile: Boolean,
    ): ResponseEntity<Response> {
        if (variantIds.size != quantities.size) {
            return builder.badRequest()
                .message("商品列表与数量列表必须一一对应")
                .build()
        }

        data class OptionData(
            val currency: String,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
        )

        data class AttributeData(val code: String, val value: String)

        data class ShippingPolicyData(
            val currency: String,
            val method: String,
            val fee: BigDecimal,
            @param:JsonProperty("free_shipping_threshold") val freeShippingThreshold: BigDecimal,
            @param:JsonProperty("min_business_days") val minBusinessDays: Int,
            @param:JsonProperty("max_business_days") val maxBusinessDays: Int,
        )

        data class ItemData(
            @param:JsonProperty("variant_id")
            val variantId: Long,
            val quantity: Int,
            @param:JsonProperty("unit_price")
            val unitPrice: BigDecimal,
            @param:JsonProperty("line_total")
            val lineTotal: BigDecimal,
            val sku: String,
            val color: String,
            val size: String?,
            @param:JsonProperty("variant_attributes")
            val variantAttributes: List<AttributeData>,
        )

        data class Response(
            @param:JsonProperty("quote_id")
            val quoteId: UUID,
            val currency: String,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            @param:JsonProperty("items_subtotal")
            val itemsSubtotal: BigDecimal,
            @param:JsonProperty("shipping_fee")
            val shippingFee: BigDecimal,
            @param:JsonProperty("shipping_method")
            val shippingMethod: String,
            @param:JsonProperty("shipping_policy")
            val shippingPolicy: ShippingPolicyData,
            @param:JsonProperty("tax_amount")
            val taxAmount: BigDecimal,
            @param:JsonProperty("discount_amount")
            val discountAmount: BigDecimal,
            @param:JsonProperty("total_amount")
            val totalAmount: BigDecimal,
            @param:JsonProperty("expires_at")
            val expiresAt: String,
            @param:JsonProperty("available_options")
            val availableOptions: List<OptionData>,
            val items: List<ItemData>,
        )

        val quote = orderService.quoteOrder(
            customerId = userId,
            command = QuoteOrderCommand(
                items = variantIds.zip(quantities).map { (variantId, quantity) ->
                    OrderLineCommand(variantId, quantity)
                },
                addressId = addressId,
                currency = currency,
                mobile = mobile,
            ),
        )
        val rs = Response(
            quoteId = quote.quoteId,
            currency = quote.currency.name,
            paymentProvider = quote.currency.paymentProvider,
            itemsSubtotal = quote.amounts.itemsSubtotal,
            shippingFee = quote.amounts.shippingFee,
            shippingMethod = quote.shippingMethod,
            shippingPolicy = ShippingPolicyData(
                currency = quote.shippingPolicy.currency,
                method = quote.shippingPolicy.method,
                fee = quote.shippingPolicy.fee,
                freeShippingThreshold = quote.shippingPolicy.freeShippingThreshold,
                minBusinessDays = quote.shippingPolicy.minBusinessDays,
                maxBusinessDays = quote.shippingPolicy.maxBusinessDays,
            ),
            taxAmount = quote.amounts.taxAmount,
            discountAmount = quote.amounts.discountAmount,
            totalAmount = quote.amounts.totalAmount,
            expiresAt = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(quote.expiresAt),
            availableOptions = quote.availableOptions.map { OptionData(it.name, it.paymentProvider) },
            items = quote.items.map {
                ItemData(
                    variantId = it.variantId,
                    quantity = it.quantity,
                    unitPrice = it.unitPrice,
                    lineTotal = it.lineTotal,
                    sku = it.options.sku,
                    color = it.options.color,
                    size = it.options.size,
                    variantAttributes = it.options.attributes.map { (code, value) -> AttributeData(code, value) },
                )
            },
        )
        return builder.ok().data(rs).build()
    }

    /**
     * @api 创建订单
     * @param idempotencyKey 服务端签发的幂等键（必须先调用申请接口）
     * @param variantIds SKU ID 列表
     * @param quantities 各 SKU 对应的购买数量
     * @param addressId 配送地址 ID
     * @param clientMessage 客户留言
     */
    @PostMapping("/api/orders")
    fun placeOrder(
        @AuthenticationPrincipal userId: Long,
        @RequestHeader("Idempotency-Key") @NotBlank idempotencyKey: String,
        @RequestParam("variant_ids") @Size(min = 1, max = 10) variantIds: List<Long>,
        @RequestParam("quantities") @Size(min = 1, max = 10) quantities: List<Int>,
        @RequestParam("address_id") addressId: UUID,
        @RequestParam("client_message", required = false) @Size(max = 500) clientMessage: String?,
        @RequestParam("currency", required = false) currency: String? = null,
        @RequestParam("quote_id", required = false) quoteId: UUID? = null,
    ): ResponseEntity<Response> {
        if (variantIds.size != quantities.size) {
            return builder.badRequest()
                .message("商品列表与数量列表必须一一对应")
                .build()
        }
        if (variantIds.any { it < 1 } || quantities.any { it !in 1..99 }) {
            return builder.badRequest()
                .message("SKU ID 必须大于 0，数量必须在 1 到 99 之间")
                .build()
        }

        data class ItemData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("variant_id")
            val variantId: Long,
            val sku: String,
            @param:JsonProperty("product_snapshot")
            val productSnapshot: String,
            @param:JsonProperty("unit_price")
            val unitPrice: BigDecimal,
            val quantity: Int,
            @param:JsonProperty("line_total")
            val lineTotal: BigDecimal,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
        )

        data class AddressData(
            val name: String,
            val phone: String,
            val country: String,
            @param:JsonProperty("state_or_province")
            val stateOrProvince: String?,
            val city: String,
            val district: String?,
            @param:JsonProperty("postal_code")
            val postalCode: String?,
            val address1: String,
            val address2: String?,
            val company: String?,
            @param:JsonProperty("delivery_instructions")
            val deliveryInstructions: String?,
        )

        data class Response(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            val status: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("items_subtotal")
            val itemsSubtotal: BigDecimal,
            @param:JsonProperty("shipping_fee")
            val shippingFee: BigDecimal,
            @param:JsonProperty("tax_amount")
            val taxAmount: BigDecimal,
            @param:JsonProperty("discount_amount")
            val discountAmount: BigDecimal,
            @param:JsonProperty("total_amount")
            val totalAmount: BigDecimal,
            val currency: String,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            @param:JsonProperty("payment_intent_id")
            val paymentIntentId: String?,
            @param:JsonProperty("shipping_address")
            val shippingAddress: AddressData,
            @param:JsonProperty("client_message")
            val clientMessage: String?,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant?,
            @param:JsonProperty("paid_at")
            val paidAt: Instant?,
            @param:JsonProperty("cancelled_at")
            val cancelledAt: Instant?,
            @param:JsonProperty("shipped_at")
            val shippedAt: Instant?,
            @param:JsonProperty("delivered_at")
            val deliveredAt: Instant?,
            @param:JsonProperty("cancel_reason")
            val cancelReason: String?,
            @param:JsonProperty("created_at")
            val createdAt: Instant?,
            @param:JsonProperty("updated_at")
            val updatedAt: Instant?,
            val items: List<ItemData>,
        )

        val view = orderService.placeOrder(
            customerId = userId,
            command = PlaceOrderCommand(
                items = variantIds.zip(quantities).map { (variantId, quantity) ->
                    OrderLineCommand(variantId, quantity)
                },
                addressId = addressId,
                clientMessage = clientMessage,
                currency = currency,
                quoteId = quoteId,
            ),
            idempotencyKey = idempotencyKey,
        )
        val order = view.order
        val address = order.shippingAddress
        val rs = Response(
            id = requireNotNull(order.id),
            orderNo = order.orderNo,
            customerId = order.customerId,
            status = order.customerFacingStatus.name,
            paymentStatus = order.paymentStatus.name,
            itemsSubtotal = order.itemsSubtotal,
            shippingFee = order.shippingFee,
            taxAmount = order.taxAmount,
            discountAmount = order.discountAmount,
            totalAmount = order.totalAmount,
            currency = order.currency,
            paymentProvider = order.effectivePaymentProvider,
            paymentIntentId = order.paymentIntentId,
            shippingAddress = AddressData(
                name = address.name,
                phone = address.phone,
                country = address.country,
                stateOrProvince = address.stateOrProvince,
                city = address.city,
                district = address.district,
                postalCode = address.postalCode,
                address1 = address.address1,
                address2 = address.address2,
                company = address.company,
                deliveryInstructions = address.deliveryInstructions,
            ),
            clientMessage = order.clientMessage,
            expiresAt = order.expiresAt,
            paidAt = order.paidAt,
            cancelledAt = order.cancelledAt,
            shippedAt = order.shippedAt,
            deliveredAt = order.deliveredAt,
            cancelReason = order.cancelReason,
            createdAt = order.createdAt,
            updatedAt = order.updatedAt,
            items = view.items.map {
                ItemData(
                    id = requireNotNull(it.id),
                    productId = it.productId,
                    variantId = it.variantId,
                    sku = it.sku,
                    productSnapshot = it.productSnapshot,
                    unitPrice = it.unitPrice,
                    quantity = it.quantity,
                    lineTotal = it.lineTotal,
                    createdAt = it.createdAt,
                )
            },
        )
        return builder.created()
            .data(rs)
            .build()
    }

    /**
     * @api 获取我的订单列表
     * @param page 分页页码
     * @param pageSize 分页每页数量
     */
    @GetMapping("/api/orders")
    fun getCustomerOrders(
        @AuthenticationPrincipal userId: Long,
        @RequestParam("page", defaultValue = "1") @Min(1) page: Int,
        @RequestParam("size", defaultValue = "25") @Min(1) @Max(100) pageSize: Int,
        @RequestParam("status", required = false) status: String? = null,
    ): ResponseEntity<Response> {
        data class ItemData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("variant_id")
            val variantId: Long,
            val sku: String,
            @param:JsonProperty("product_snapshot")
            val productSnapshot: String,
            @param:JsonProperty("unit_price")
            val unitPrice: BigDecimal,
            val quantity: Int,
            @param:JsonProperty("line_total")
            val lineTotal: BigDecimal,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
        )

        data class AddressData(
            val name: String,
            val phone: String,
            val country: String,
            @param:JsonProperty("state_or_province")
            val stateOrProvince: String?,
            val city: String,
            val district: String?,
            @param:JsonProperty("postal_code")
            val postalCode: String?,
            val address1: String,
            val address2: String?,
            val company: String?,
            @param:JsonProperty("delivery_instructions")
            val deliveryInstructions: String?,
        )

        data class OrderData(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            val status: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("has_refund_history")
            val hasRefundHistory: Boolean,
            @param:JsonProperty("items_subtotal")
            val itemsSubtotal: BigDecimal,
            @param:JsonProperty("shipping_fee")
            val shippingFee: BigDecimal,
            @param:JsonProperty("tax_amount")
            val taxAmount: BigDecimal,
            @param:JsonProperty("discount_amount")
            val discountAmount: BigDecimal,
            @param:JsonProperty("total_amount")
            val totalAmount: BigDecimal,
            val currency: String,
            @param:JsonProperty("payment_intent_id")
            val paymentIntentId: String?,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            @param:JsonProperty("payment_cancellation_pending")
            val paymentCancellationPending: Boolean,
            @param:JsonProperty("shipping_address")
            val shippingAddress: AddressData,
            @param:JsonProperty("client_message")
            val clientMessage: String?,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant?,
            @param:JsonProperty("paid_at")
            val paidAt: Instant?,
            @param:JsonProperty("cancelled_at")
            val cancelledAt: Instant?,
            @param:JsonProperty("shipped_at")
            val shippedAt: Instant?,
            @param:JsonProperty("delivered_at")
            val deliveredAt: Instant?,
            @param:JsonProperty("cancel_reason")
            val cancelReason: String?,
            @param:JsonProperty("refund_reason")
            val refundReason: String?,
            @param:JsonProperty("refund_reason_detail")
            val refundReasonDetail: String?,
            @param:JsonProperty("created_at")
            val createdAt: Instant?,
            @param:JsonProperty("updated_at")
            val updatedAt: Instant?,
            val items: List<ItemData>,
        )

        data class Pagination(val count: Int)

        data class Response(
            val list: List<OrderData>,
            val pagination: Pagination,
        )

        val statuses = status?.split(',')?.map { token ->
            OrderStatus.entries.firstOrNull { it.name == token.trim() }
                ?: throw ParamErrorException("status 必须是大写订单状态，多个状态用英文逗号分隔")
        }?.toSet()
        val pagedData = orderService.listCustomer(userId, OrderPageQuery(page - 1, pageSize, statuses))
        val list = pagedData.content.map { view ->
            val order = view.order
            val address = order.shippingAddress
            OrderData(
                id = requireNotNull(order.id),
                orderNo = order.orderNo,
                customerId = order.customerId,
                status = order.customerFacingStatus.name,
                paymentStatus = order.paymentStatus.name,
                hasRefundHistory = order.hasRefundHistory(),
                itemsSubtotal = order.itemsSubtotal,
                shippingFee = order.shippingFee,
                taxAmount = order.taxAmount,
                discountAmount = order.discountAmount,
                totalAmount = order.totalAmount,
                currency = order.currency,
                paymentIntentId = order.paymentIntentId,
                paymentProvider = order.effectivePaymentProvider,
                paymentCancellationPending = order.paymentCancellationPending,
                shippingAddress = AddressData(
                    name = address.name,
                    phone = address.phone,
                    country = address.country,
                    stateOrProvince = address.stateOrProvince,
                    city = address.city,
                    district = address.district,
                    postalCode = address.postalCode,
                    address1 = address.address1,
                    address2 = address.address2,
                    company = address.company,
                    deliveryInstructions = address.deliveryInstructions,
                ),
                clientMessage = order.clientMessage,
                expiresAt = order.expiresAt,
                paidAt = order.paidAt,
                cancelledAt = order.cancelledAt,
                shippedAt = order.shippedAt,
                deliveredAt = order.deliveredAt,
                cancelReason = order.cancelReason,
                refundReason = order.refundReason,
                refundReasonDetail = order.refundReasonDetail,
                createdAt = order.createdAt,
                updatedAt = order.updatedAt,
                items = view.items.map {
                    ItemData(
                        id = requireNotNull(it.id),
                        productId = it.productId,
                        variantId = it.variantId,
                        sku = it.sku,
                        productSnapshot = it.productSnapshot,
                        unitPrice = it.unitPrice,
                        quantity = it.quantity,
                        lineTotal = it.lineTotal,
                        createdAt = it.createdAt,
                    )
                },
            )
        }
        val rs = Response(list, Pagination(pagedData.totalPages))
        return builder.ok()
            .data(rs)
            .build()
    }

    /**
     * @api 获取订单详情
     * @param orderNo 订单编号
     */
    @GetMapping("/api/orders/{orderNo}")
    fun getCustomerOrder(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("orderNo") orderNo: String,
    ): ResponseEntity<Response> {
        data class ItemData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("variant_id")
            val variantId: Long,
            val sku: String,
            @param:JsonProperty("product_snapshot")
            val productSnapshot: String,
            @param:JsonProperty("unit_price")
            val unitPrice: BigDecimal,
            val quantity: Int,
            @param:JsonProperty("line_total")
            val lineTotal: BigDecimal,
            @param:JsonProperty("created_at")
            val createdAt: LocalDateTime?,
        )

        data class AddressData(
            val name: String,
            val phone: String,
            val country: String,
            @param:JsonProperty("state_or_province")
            val stateOrProvince: String?,
            val city: String,
            val district: String?,
            @param:JsonProperty("postal_code")
            val postalCode: String?,
            val address1: String,
            val address2: String?,
            val company: String?,
            @param:JsonProperty("delivery_instructions")
            val deliveryInstructions: String?,
        )

        data class Response(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            @param:JsonProperty("customer_id")
            val customerId: Long,
            val status: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("items_subtotal")
            val itemsSubtotal: BigDecimal,
            @param:JsonProperty("shipping_fee")
            val shippingFee: BigDecimal,
            @param:JsonProperty("tax_amount")
            val taxAmount: BigDecimal,
            @param:JsonProperty("discount_amount")
            val discountAmount: BigDecimal,
            @param:JsonProperty("total_amount")
            val totalAmount: BigDecimal,
            val currency: String,
            @param:JsonProperty("payment_intent_id")
            val paymentIntentId: String?,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            @param:JsonProperty("payment_cancellation_pending")
            val paymentCancellationPending: Boolean,
            @param:JsonProperty("shipping_address")
            val shippingAddress: AddressData,
            @param:JsonProperty("client_message")
            val clientMessage: String?,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant?,
            @param:JsonProperty("paid_at")
            val paidAt: Instant?,
            @param:JsonProperty("cancelled_at")
            val cancelledAt: Instant?,
            @param:JsonProperty("shipped_at")
            val shippedAt: Instant?,
            @param:JsonProperty("delivered_at")
            val deliveredAt: Instant?,
            @param:JsonProperty("auto_receipt_earliest_at")
            val autoReceiptEarliestAt: String?,
            @param:JsonProperty("auto_receipt_waiting_reason")
            val autoReceiptWaitingReason: String?,
            @param:JsonProperty("cancel_reason")
            val cancelReason: String?,
            @param:JsonProperty("refund_reason")
            val refundReason: String?,
            @param:JsonProperty("refund_reason_detail")
            val refundReasonDetail: String?,
            @param:JsonProperty("has_refund_history")
            val hasRefundHistory: Boolean,
            @param:JsonProperty("created_at")
            val createdAt: Instant?,
            @param:JsonProperty("updated_at")
            val updatedAt: Instant?,
            val items: List<ItemData>,
        )

        val view = orderService.getCustomer(userId, orderNo)
        val order = view.order
        val address = order.shippingAddress
        val autoReceiptSchedule = autoReceiptScheduleService.scheduleFor(order)
        val rs = Response(
            id = requireNotNull(order.id),
            orderNo = order.orderNo,
            customerId = order.customerId,
            status = order.customerFacingStatus.name,
            paymentStatus = order.paymentStatus.name,
            hasRefundHistory = order.hasRefundHistory(),
            itemsSubtotal = order.itemsSubtotal,
            shippingFee = order.shippingFee,
            taxAmount = order.taxAmount,
            discountAmount = order.discountAmount,
            totalAmount = order.totalAmount,
            currency = order.currency,
            paymentIntentId = order.paymentIntentId,
            paymentProvider = order.effectivePaymentProvider,
            paymentCancellationPending = order.paymentCancellationPending,
            shippingAddress = AddressData(
                name = address.name,
                phone = address.phone,
                country = address.country,
                stateOrProvince = address.stateOrProvince,
                city = address.city,
                district = address.district,
                postalCode = address.postalCode,
                address1 = address.address1,
                address2 = address.address2,
                company = address.company,
                deliveryInstructions = address.deliveryInstructions,
            ),
            clientMessage = order.clientMessage,
            expiresAt = order.expiresAt,
            paidAt = order.paidAt,
            cancelledAt = order.cancelledAt,
            shippedAt = order.shippedAt,
            deliveredAt = order.deliveredAt,
            autoReceiptEarliestAt = autoReceiptSchedule?.earliestAt?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            autoReceiptWaitingReason = autoReceiptSchedule?.waitingReason?.name,
            cancelReason = order.cancelReason,
            refundReason = order.refundReason,
            refundReasonDetail = order.refundReasonDetail,
            createdAt = order.createdAt,
            updatedAt = order.updatedAt,
            items = view.items.map {
                ItemData(
                    id = requireNotNull(it.id),
                    productId = it.productId,
                    variantId = it.variantId,
                    sku = it.sku,
                    productSnapshot = it.productSnapshot,
                    unitPrice = it.unitPrice,
                    quantity = it.quantity,
                    lineTotal = it.lineTotal,
                    createdAt = it.createdAt,
                )
            },
        )
        return builder.ok()
            .data(rs)
            .build()
    }

    /**
     * @api 将订单收货地址设为默认地址
     * @param orderNo 订单编号
     */
    @PostMapping("/api/orders/{order_no}/shipping-address/default")
    fun saveOrderShippingAddressAsDefault(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("order_no") orderNo: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: UUID,
            val label: String?,
            val name: String,
            val phone: String,
            val company: String?,
            @param:JsonProperty("country_code")
            val countryCode: String,
            @param:JsonProperty("state_or_province")
            val stateOrProvince: String?,
            val city: String,
            val district: String?,
            @param:JsonProperty("postal_code")
            val postalCode: String?,
            @param:JsonProperty("address_line1")
            val addressLine1: String,
            @param:JsonProperty("address_line2")
            val addressLine2: String?,
            @param:JsonProperty("is_default")
            val isDefault: Boolean,
            @param:JsonProperty("delivery_instructions")
            val deliveryInstructions: String?,
        )

        val address = orderService.saveShippingAddressAsDefault(userId, orderNo)
        val rs = Response(
            id = address.id,
            label = address.label,
            name = address.name,
            phone = address.phone,
            company = address.company,
            countryCode = address.country,
            stateOrProvince = address.stateOrProvince,
            city = address.city,
            district = address.district,
            postalCode = address.postalCode,
            addressLine1 = address.address1,
            addressLine2 = address.address2,
            isDefault = address.isDefault,
            deliveryInstructions = address.deliveryInstructions,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 创建或取得当前用户待支付订单的 Stripe Checkout 支付会话 */
    @PostMapping("/api/orders/{orderNo}/checkout")
    fun openCheckout(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("orderNo") orderNo: String,
        @RequestParam("mobile", required = false) mobile: Boolean? = null,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("order_no")
            val orderNo: String,
            val status: String,
            @param:JsonProperty("checkout_url")
            val checkoutUrl: String,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            val currency: String,
        )

        val checkout = if (mobile == true) orderCheckoutService.openCheckout(userId, orderNo, true)
        else orderCheckoutService.openCheckout(userId, orderNo)
        return builder.ok()
            .data(
                Response(
                    orderNo = checkout.orderNo,
                    status = checkout.status.name,
                    checkoutUrl = checkout.checkoutUrl,
                    expiresAt = checkout.expiresAt,
                    paymentProvider = checkout.paymentProvider,
                    currency = checkout.currency,
                ),
            )
            .build()
    }

    /**
     * @api 获取订单支付状态
     * @param orderNo 订单编号
     */
    @GetMapping("/api/orders/{orderNo}/payment")
    fun getPayment(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("orderNo") orderNo: String,
    ): ResponseEntity<Response> {
        data class Response(
            @param:JsonProperty("order_no")
            val orderNo: String,
            val status: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("checkout_session_id")
            val checkoutSessionId: String?,
            @param:JsonProperty("expires_at")
            val expiresAt: Instant?,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String,
            val currency: String,
            @param:JsonProperty("provider_trade_no")
            val providerTradeNo: String?,
            @param:JsonProperty("payment_cancellation_pending")
            val cancellationPending: Boolean,
        )

        val payment = orderService.getPayment(userId, orderNo)
        val rs = Response(
            orderNo = payment.orderNo,
            status = payment.status.name,
            paymentStatus = payment.paymentStatus.name,
            checkoutSessionId = payment.checkoutSessionId,
            expiresAt = payment.expiresAt,
            paymentProvider = payment.paymentProvider,
            currency = payment.currency,
            providerTradeNo = payment.providerTradeNo,
            cancellationPending = payment.cancellationPending,
        )
        return builder.ok()
            .data(rs)
            .build()
    }

    /**
     * @api 取消订单
     * @param orderNo 订单编号
     * @param reason 取消原因
     */
    @PostMapping("/api/orders/{orderNo}/cancel")
    fun cancelOrder(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("orderNo") orderNo: String,
        @RequestParam("reason", required = false) @Size(max = 200) reason: String?,
    ): ResponseEntity<Response> {
        data class ItemData(
            val id: Long,
            @param:JsonProperty("product_id")
            val productId: Long,
            @param:JsonProperty("variant_id")
            val variantId: Long,
            val sku: String,
            @param:JsonProperty("product_snapshot")
            val productSnapshot: String,
            @param:JsonProperty("unit_price")
            val unitPrice: BigDecimal,
            val quantity: Int,
            @param:JsonProperty("line_total")
            val lineTotal: BigDecimal,
        )

        data class Response(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            val status: String,
            @param:JsonProperty("cancel_reason")
            val cancelReason: String?,
            val items: List<ItemData>,
        )

        val view = orderService.cancel(userId, orderNo, reason)
        val order = view.order
        val rs = Response(
            id = requireNotNull(order.id),
            orderNo = order.orderNo,
            status = order.status.name,
            cancelReason = order.cancelReason,
            items = view.items.map {
                ItemData(
                    id = requireNotNull(it.id),
                    productId = it.productId,
                    variantId = it.variantId,
                    sku = it.sku,
                    productSnapshot = it.productSnapshot,
                    unitPrice = it.unitPrice,
                    quantity = it.quantity,
                    lineTotal = it.lineTotal,
                )
            },
        )
        return builder.ok()
            .data(rs)
            .build()
    }

    /**
     * @api 确认完成订单
     * @param orderNo 订单编号
     */
    @PostMapping("/api/orders/{order_no}/complete")
    fun completeOrder(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("order_no") orderNo: String,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            val status: String,
        )

        val order = orderService.complete(userId, orderNo)
        val rs = Response(
            id = requireNotNull(order.id),
            orderNo = order.orderNo,
            status = order.customerFacingStatus.name,
        )
        return builder.ok()
            .data(rs)
            .build()
    }

    /**
     * @api 申请退款
     * @param orderNo 订单编号
     * @param reason 退款原因
     */
    @PostMapping("/api/orders/{order_no}/refund")
    fun refundOrder(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("order_no") orderNo: String,
        @RequestParam("reason", required = false) @Size(max = 64) reason: String?,
        @RequestParam("reason_detail", required = false) @Size(max = 200) reasonDetail: String?,
    ): ResponseEntity<Response> {
        data class Response(
            val id: Long,
            @param:JsonProperty("order_no")
            val orderNo: String,
            val status: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("cancel_reason")
            val cancelReason: String?,
            @param:JsonProperty("refund_requested_at")
            val refundRequestedAt: java.time.LocalDateTime?,
            @param:JsonProperty("refund_reason")
            val refundReason: String?,
            @param:JsonProperty("refund_reason_detail")
            val refundReasonDetail: String?,
        )

        val view = orderService.refundCustomer(userId, orderNo, reason, reasonDetail)
        val order = view.order
        val rs = Response(
            id = requireNotNull(order.id),
            orderNo = order.orderNo,
            status = order.status.name,
            paymentStatus = order.paymentStatus.name,
            cancelReason = order.cancelReason,
            refundRequestedAt = order.refundRequestedAt,
            refundReason = order.refundReason,
            refundReasonDetail = order.refundReasonDetail,
        )
        return builder.ok().data(rs).build()
    }

    /** @api 查询退款状态 */
    @GetMapping("/api/orders/{order_no}/refund-status")
    fun queryRefundStatus(
        @AuthenticationPrincipal userId: Long,
        @PathVariable("order_no") orderNo: String,
    ): ResponseEntity<Response> {
        data class RefundData(
            @param:JsonProperty("stripe_refund_id")
            val stripeRefundId: String?,
            @param:JsonProperty("provider_refund_id")
            val providerRefundId: String?,
            @param:JsonProperty("provider_refund_status")
            val providerRefundStatus: String,
            @param:JsonProperty("refund_amount")
            val refundAmount: BigDecimal,
            val currency: String,
        )

        data class Response(
            @param:JsonProperty("order_no")
            val orderNo: String,
            @param:JsonProperty("order_status")
            val orderStatus: String,
            @param:JsonProperty("payment_status")
            val paymentStatus: String,
            @param:JsonProperty("stripe_refund_id")
            val stripeRefundId: String?,
            @param:JsonProperty("provider_refund_id")
            val providerRefundId: String?,
            @param:JsonProperty("payment_provider")
            val paymentProvider: String?,
            @param:JsonProperty("provider_refund_status")
            val providerRefundStatus: String?,
            @param:JsonProperty("refund_amount")
            val refundAmount: BigDecimal?,
            val currency: String?,
            @param:JsonProperty("amount_matches_order")
            val amountMatchesOrder: Boolean?,
            @param:JsonProperty("refunded_amount")
            val refundedAmount: BigDecimal,
            @param:JsonProperty("remaining_refundable_amount")
            val remainingRefundableAmount: BigDecimal,
            val refunds: List<RefundData>,
        )

        val refund = orderService.queryCustomerRefund(userId, orderNo)
        val rs = Response(
            orderNo = refund.orderNo,
            orderStatus = refund.orderStatus.name,
            paymentStatus = refund.paymentStatus.name,
            stripeRefundId = refund.stripeRefundId,
            providerRefundId = refund.providerRefundId,
            paymentProvider = refund.paymentProvider,
            providerRefundStatus = refund.providerRefundStatus,
            refundAmount = refund.refundAmount,
            currency = refund.currency,
            amountMatchesOrder = refund.amountMatchesOrder,
            refundedAmount = refund.refundedAmount,
            remainingRefundableAmount = refund.remainingRefundableAmount,
            refunds = refund.refunds.map {
                RefundData(
                    stripeRefundId = it.stripeRefundId,
                    providerRefundId = it.providerRefundId,
                    providerRefundStatus = it.providerRefundStatus,
                    refundAmount = it.refundAmount.value,
                    currency = it.refundAmount.currency,
                )
            },
        )
        return builder.ok().data(rs).build()
    }

}
