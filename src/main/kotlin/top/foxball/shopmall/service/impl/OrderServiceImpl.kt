package top.foxball.shopmall.service.impl

import org.springframework.dao.DataAccessException
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.config.OrderProperties
import top.foxball.shopmall.config.ShippingPolicy
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.customerFacingStatus
import top.foxball.shopmall.entity.jdbc.effectivePaymentProvider
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.BusinessException
import top.foxball.shopmall.handler.EmailNotVerifiedException
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.IdempotencyKeyInvalidException
import top.foxball.shopmall.handler.InsufficientStockException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderProcessingException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.OrderSubmissionRejectedException
import top.foxball.shopmall.handler.OrderWindowLimitException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ResourceNotFoundException
import top.foxball.shopmall.handler.UserDisabledException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminOrderCapabilities
import top.foxball.shopmall.service.AdminOrderDetails
import top.foxball.shopmall.service.AdminOrderQuery
import top.foxball.shopmall.service.CheckoutCurrency
import top.foxball.shopmall.service.CheckoutQuote
import top.foxball.shopmall.service.CheckoutShippingPolicy
import top.foxball.shopmall.service.CheckoutVariantOptions
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderLineCommand
import top.foxball.shopmall.service.OrderPageQuery
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.OrderPaymentView
import top.foxball.shopmall.service.OrderRefundView
import top.foxball.shopmall.service.OrderService
import top.foxball.shopmall.service.OrderStockMovementKind
import top.foxball.shopmall.service.OrderView
import top.foxball.shopmall.service.PaymentInventoryReview
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PlaceOrderCommand
import top.foxball.shopmall.service.QuoteOrderCommand
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.OrderIdempotencyService
import top.foxball.shopmall.shared.OrderNoGenerator
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDateTime
import java.util.UUID

@Service
@Transactional(readOnly = true)
class OrderServiceImpl(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val shipmentItemRepository: ShipmentItemRepository,
    private val productVariantRepository: ProductVariantRepository,
    private val userRepository: UserRepository,
    private val userService: UserService,
    private val adminAccessService: AdminAccessService,
    private val eventPublisher: DomainEventPublisher,
    private val paymentService: OrderPaymentService,
    private val idempotencyService: OrderIdempotencyService,
    private val orderIdempotencyKeyService: OrderIdempotencyKeyService,
    private val orderNoGenerator: OrderNoGenerator,
    private val orderProperties: OrderProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val outboxEventRepository: OutboxEventRepository,
    private val productRepository: ProductRepository,
    private val checkoutCancellationGuard: CheckoutCancellationGuard,
    transactionManager: PlatformTransactionManager,
    private val shippingPolicy: ShippingPolicy = ShippingPolicy(
        policies = mapOf(
            "US" to ShippingPolicy.CountryPolicy(
                fee = BigDecimal.ZERO,
                freeShippingThreshold = BigDecimal.ZERO,
            ),
        ),
    ),
    private val checkoutQuoteService: CheckoutQuoteService? = null,
) : OrderService {
    private val cancellationTransactions = TransactionTemplate(transactionManager)

    override fun quoteOrder(customerId: Long, command: QuoteOrderCommand): CheckoutQuote {
        val currency = checkoutCurrency(command.currency)
        val lines = normalizeCheckoutLines(command.items)
        checkoutCustomer(customerId)
        val address = checkoutAddress(customerId, command.addressId, quoted = false)
        val destinationPolicy = requireNotNull(shippingPolicy.resolveDestination(address.country).policy)
        val quoteService = checkNotNull(checkoutQuoteService)
        val variants = productVariantRepository.findAllById(lines.map(OrderLineCommand::variantId))
            .associateBy { requireNotNull(it.id) }
        val sourcePrices = lines.associate { line ->
            val variant = variants[line.variantId]
            requireCheckoutProduct(line.variantId, variant, variant?.product, quoted = false)
            val availableVariant = requireNotNull(variant)
            if (availableVariant.warehouseVolume < line.quantity) {
                throw InsufficientStockException("SKU 库存不足: ${line.variantId}")
            }
            line.variantId to availableVariant.price
        }
        val pricingByCurrency = CheckoutCurrency.entries.mapNotNull { option ->
            val rate = if (option == CheckoutCurrency.CNY) {
                quoteService.alipayRate(command.mobile) ?: return@mapNotNull null
            } else {
                null
            }
            try {
                option to CheckoutPricing.calculate(option, rate, lines, sourcePrices) { subtotal ->
                    shippingPolicy.feeForSubtotal(address.country, subtotal)
                }
            } catch (ex: CheckoutAmountOutOfRangeException) {
                if (currency == option) throw ex
                null
            }
        }.toMap()
        val pricing = pricingByCurrency[currency] ?: throw CheckoutQuoteConflictException()
        return quoteService.issue(
            customerId,
            command.addressId,
            address,
            command.mobile,
            pricing,
            pricingByCurrency.keys.toList(),
            variants.mapValues { (_, variant) -> variant.checkoutOptions() },
            shippingPolicy.fingerprint(address.country),
        ).copy(
            shippingMethod = destinationPolicy.method,
            shippingPolicy = CheckoutShippingPolicy(
                currency = destinationPolicy.currency,
                method = destinationPolicy.method,
                fee = destinationPolicy.fee,
                freeShippingThreshold = destinationPolicy.freeShippingThreshold,
                minBusinessDays = destinationPolicy.minBusinessDays,
                maxBusinessDays = destinationPolicy.maxBusinessDays,
            ),
        )
    }

    @Transactional
    override fun placeOrder(
        customerId: Long,
        command: PlaceOrderCommand,
        idempotencyKey: String,
    ): OrderView {
        val currency = checkoutCurrency(command.currency)
        if (command.clientMessage != null && command.clientMessage.length > MAX_CLIENT_MESSAGE_LENGTH) {
            throw ParamErrorException("客户留言不能超过 $MAX_CLIENT_MESSAGE_LENGTH 个字符")
        }
        val clientKey = idempotencyKey.trim()
        val dbRequestHash = OrderIdempotencyService.requestHash(command, currency)
        val acquisition = try {
            idempotencyService.acquire(customerId, clientKey, dbRequestHash)
        } catch (ex: DataAccessException) {
            val previousOrderNo = idempotencyService.replayOrderNo(customerId, clientKey, dbRequestHash) ?: throw ex
            return getCustomer(customerId, previousOrderNo)
        }
        if (acquisition is OrderIdempotencyService.Acquisition.Completed && acquisition.requestHash != null) {
            if (acquisition.requestHash != dbRequestHash) throw IdempotencyConflictException()
            return getCustomer(customerId, acquisition.orderNo)
        }
        val previousOrderNo = try {
            idempotencyService.replayOrderNo(customerId, clientKey, dbRequestHash)
        } catch (ex: RuntimeException) {
            if (acquisition is OrderIdempotencyService.Acquisition.Acquired) {
                runCatching { idempotencyService.release(acquisition) }
                    .onFailure { logger.warn("Failed to release idempotency key for user {}", customerId, it) }
            }
            throw ex
        }
        if (previousOrderNo != null) {
            if (acquisition is OrderIdempotencyService.Acquisition.Acquired) {
                runCatching { idempotencyService.complete(acquisition, previousOrderNo) }
                    .onFailure { logger.error("Failed to cache idempotency replay for order {}", previousOrderNo, it) }
            }
            return getCustomer(customerId, previousOrderNo)
        }

        return when (acquisition) {
            is OrderIdempotencyService.Acquisition.Acquired -> {
                var authorized = false
                try {
                    val view = run {
                        // 锁用户行串行化同一用户的并发下单，并在锁内复检下单窗口。
                        val customer = userRepository.findByIdForUpdate(customerId)
                            ?: throw ResourceNotFoundException("用户不存在")
                        idempotencyService.replayOrderNo(customerId, clientKey, dbRequestHash)?.let {
                            return@run getCustomer(customerId, it)
                        }
                        authorized = orderIdempotencyKeyService.isValidFor(customerId, clientKey)
                        if (!authorized) throw IdempotencyKeyInvalidException()
                        if (!customer.enabled || customer.status != Status.ACTIVE) throw UserDisabledException()
                        if (!customer.emailVerified) throw EmailNotVerifiedException()
                        enforceCreationWindow(customerId)
                        val quoted = command.quoteId != null
                        if (currency == CheckoutCurrency.CNY && !quoted) throw CheckoutQuoteConflictException()
                        val normalizedLines = normalizeCheckoutLines(command.items)

                        // 与目录写入保持一致：按 ID 先锁商品，再锁 SKU。父商品锁覆盖下架和软删除。
                        val variantIds = normalizedLines.map(OrderLineCommand::variantId)
                        val productIds = productVariantRepository.findProductIdsByVariantIds(variantIds)
                        val productsById = productRepository.findAllByIdForUpdate(productIds)
                            .associateBy { requireNotNull(it.id) }
                        val variantsById = productVariantRepository.findAllByIdForUpdate(variantIds)
                            .associateBy { requireNotNull(it.id) }
                        val sourcePrices = normalizedLines.associate { line ->
                            val variant = variantsById[line.variantId]
                            requireCheckoutProduct(
                                line.variantId,
                                variant,
                                productsById[variant?.product?.id],
                                quoted,
                            )
                            val availableVariant = requireNotNull(variant)
                            if (quoted && availableVariant.warehouseVolume < line.quantity) {
                                throw CheckoutQuoteConflictException()
                            }
                            line.variantId to availableVariant.price
                        }
                        val address = checkoutAddress(customerId, command.addressId, quoted)
                        val pricing = if (command.quoteId != null) {
                            checkNotNull(checkoutQuoteService).validate(
                                customerId,
                                command.quoteId,
                                command.addressId,
                                address,
                                currency,
                                normalizedLines,
                                sourcePrices,
                                variantsById.mapValues { (_, variant) -> variant.checkoutOptions() },
                                shippingPolicy.fingerprint(address.country),
                            )
                        } else {
                            CheckoutPricing.calculate(currency, null, normalizedLines, sourcePrices) { subtotal ->
                                shippingPolicy.feeForSubtotal(address.country, subtotal)
                            }
                        }

                        // 使用服务端商品价格和展示数据构造订单快照；后续商品改价或修改展示信息不会影响历史订单。
                        val orderItems = pricing.lines.map { line ->
                            val variant = variantsById.getValue(line.variantId)
                            val product = productsById.getValue(requireNotNull(variant.product?.id))
                            val snapshot = linkedMapOf<String, Any?>(
                                "productId" to product.id,
                                "variantId" to variant.id,
                                "sku" to variant.sku,
                                "productType" to requireNotNull(product.productType).code,
                                "name" to product.name,
                                "color" to variant.color,
                                "size" to variant.size,
                                "currency" to currency.name,
                                "attributes" to product.attributes.associate { it.code to it.value },
                                "variantAttributes" to variant.attributes.associate { it.code to it.value },
                                "primaryImage" to product.images.firstOrNull { it.primary }?.url,
                            )
                            OrderItem(
                                productId = requireNotNull(product.id),
                                variantId = requireNotNull(variant.id),
                                sku = variant.sku,
                                productSnapshot = objectMapper.writeValueAsString(snapshot),
                                unitPrice = line.unitPrice,
                                quantity = line.quantity,
                                lineTotal = line.lineTotal,
                            )
                        }
                        // saveAndFlush 立即取得订单主键并尽早暴露订单号、金额精度等数据库约束错误。
                        val order = orderRepository.saveAndFlush(
                            OrderEntity(
                                orderNo = orderNoGenerator.next(),
                                customerId = customerId,
                                status = OrderStatus.PENDING_PAYMENT,
                                itemsSubtotal = pricing.amounts.itemsSubtotal,
                                shippingFee = pricing.amounts.shippingFee,
                                taxAmount = pricing.amounts.taxAmount,
                                discountAmount = pricing.amounts.discountAmount,
                                totalAmount = pricing.amounts.totalAmount,
                                currency = currency.name,
                                shippingAddress = address,
                                clientMessage = command.clientMessage?.trim()?.takeIf(String::isNotEmpty),
                                expiresAt = clock.instant().plusSeconds(orderProperties.paymentTimeoutMinutes * 60),
                                paymentProvider = currency.paymentProvider,
                                checkoutFxRate = pricing.fxRate,
                            ),
                        )
                        // OrderItem 持有订单外键，必须先保存订单主表并取得主键，再批量保存订单明细。
                        orderItems.forEach { it.order = order }
                        orderItemRepository.saveAllAndFlush(orderItems)
                        val orderId = requireNotNull(order.id)

                        // 外盒事件与订单处于同一事务，只有订单成功提交后才允许异步投递 CREATED。
                        publishOrderEvent(orderId, "CREATED")
                        // DB 幂等行与订单同事务写入，保证 afterCommit Redis complete 失败时仍有 DB 兜底。
                        idempotencyService.recordOrderNo(customerId, clientKey, dbRequestHash, order.orderNo)

                        // 条件更新是库存并发控制的最终门闩；任一行失败都会使整个下单事务回滚。
                        normalizedLines.forEach { line ->
                            if (productVariantRepository.decrementStock(line.variantId, line.quantity) == 0) {
                                val current = productVariantRepository.findDetailedById(line.variantId)
                                if (current == null || current.status != ProductVariant.Status.ACTIVE ||
                                    current.product?.status != Product.Status.ACTIVE || current.product?.deletedAt != null
                                ) throw ResourceNotFoundException("SKU 不存在或已下架: ${line.variantId}")
                                throw InsufficientStockException("SKU 库存不足: ${line.variantId}")
                            }
                            eventPublisher.recordStockMovement(order.orderNo, line.variantId, -line.quantity, OrderStockMovementKind.ORDER_RESERVATION)
                        }
                        OrderView(order, orderItems)
                    }
                    check(TransactionSynchronizationManager.isSynchronizationActive()) { "下单幂等回写必须处于事务中" }
                    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                        override fun afterCommit() {
                            runCatching {
                                idempotencyService.complete(acquisition, view.order.orderNo)
                            }
                                .onFailure {
                                    logger.error(
                                        "Failed to complete idempotency key for order {}",
                                        view.order.orderNo,
                                        it,
                                    )
                                }
                            consumeIssuedKey(customerId, clientKey)
                        }

                        override fun afterCompletion(status: Int) {
                            if (status != TransactionSynchronization.STATUS_COMMITTED) {
                                runCatching { idempotencyService.release(acquisition) }
                                    .onFailure {
                                        logger.error(
                                            "Failed to release idempotency key for order {}",
                                            view.order.orderNo,
                                            it,
                                        )
                                    }
                            }
                        }
                    })
                    view
                } catch (ex: BusinessException) {
                    runCatching {
                        if (authorized) {
                            if (idempotencyService.reject(acquisition, ex.message)) consumeIssuedKey(customerId, clientKey)
                        } else {
                            idempotencyService.release(acquisition)
                        }
                    }.onFailure { logger.warn("Failed to finalize idempotency key for user {}", customerId, it) }
                    throw ex
                } catch (ex: RuntimeException) {
                    runCatching { idempotencyService.release(acquisition) }
                        .onFailure { logger.warn("Failed to release idempotency key for user {}", customerId, it) }
                    throw ex
                }
            }
            is OrderIdempotencyService.Acquisition.Pending -> {
                if (acquisition.requestHash != null && acquisition.requestHash != dbRequestHash) {
                    throw IdempotencyConflictException()
                }
                throw OrderProcessingException()
            }
            is OrderIdempotencyService.Acquisition.Completed ->
                throw IdempotencyConflictException()
            is OrderIdempotencyService.Acquisition.Rejected -> {
                if (acquisition.requestHash != null && acquisition.requestHash != dbRequestHash) {
                    throw IdempotencyConflictException()
                }
                val staleQuote = CheckoutQuoteConflictException()
                if (acquisition.requestHash == dbRequestHash) {
                    if (acquisition.message == staleQuote.message) throw staleQuote
                    throw OrderSubmissionRejectedException(acquisition.message)
                }
                throw IdempotencyConflictException(acquisition.message)
            }
        }
    }

    private fun checkoutCurrency(currency: String?): CheckoutCurrency =
        if (currency == null) CheckoutCurrency.USD else
            CheckoutCurrency.entries.firstOrNull { it.name.equals(currency.trim(), ignoreCase = true) }
                ?: throw ParamErrorException("结账币种必须为 USD 或 CNY")

    private fun normalizeCheckoutLines(items: List<OrderLineCommand>): List<OrderLineCommand> {
        if (items.isEmpty() || items.size > MAX_ORDER_LINES) {
            throw ParamErrorException("订单商品行数必须在 1 到 $MAX_ORDER_LINES 之间")
        }
        if (items.any { it.variantId < 1 || it.quantity < 1 }) {
            throw ParamErrorException("SKU 编号和数量必须为正数")
        }
        return items.groupBy(OrderLineCommand::variantId).map { (variantId, lines) ->
            val quantity = lines.sumOf { it.quantity.toLong() }
            if (quantity > orderProperties.maxQuantityPerLine) {
                throw ParamErrorException("单个商品数量不能超过 ${orderProperties.maxQuantityPerLine}")
            }
            OrderLineCommand(variantId, quantity.toInt())
        }.sortedBy(OrderLineCommand::variantId)
    }

    private fun checkoutCustomer(customerId: Long): User {
        val user = userRepository.findById(customerId).orElse(null)
            ?: throw ResourceNotFoundException("用户不存在")
        if (!user.enabled || user.status != Status.ACTIVE) throw UserDisabledException()
        return user
    }

    private fun checkoutAddress(customerId: Long, addressId: UUID, quoted: Boolean): OrderShippingAddress {
        val address = try {
            userService.getDeliveryAddress(customerId, addressId)
        } catch (ex: ForbiddenException) {
            if (quoted) throw CheckoutQuoteConflictException()
            throw ex
        }
            ?: if (quoted) throw CheckoutQuoteConflictException() else throw ResourceNotFoundException("配送地址不存在")
        val destination = shippingPolicy.resolveDestination(address.country).let { resolution ->
            when (resolution.status) {
                ShippingPolicy.DestinationStatus.SUPPORTED -> resolution.code
                ShippingPolicy.DestinationStatus.MISSING_POLICY ->
                    if (quoted) throw CheckoutQuoteConflictException() else throw CheckoutShippingPolicyMissingException()
                ShippingPolicy.DestinationStatus.OUTSIDE_MARKET ->
                    if (quoted) throw CheckoutQuoteConflictException() else throw CheckoutShippingDestinationUnsupportedException()
            }
        }
        return OrderShippingAddress(
            name = address.name,
            phone = address.phone,
            country = destination,
            stateOrProvince = address.stateOrProvince,
            city = address.city,
            district = address.district,
            postalCode = address.postalCode,
            address1 = address.address1,
            address2 = address.address2,
            company = address.company,
            deliveryInstructions = address.deliveryInstructions,
        )
    }

    private fun ProductVariant.checkoutOptions() = CheckoutVariantOptions(
        sku = sku,
        color = color,
        size = size,
        attributes = attributes.associate { it.code to it.value },
    )

    private fun requireCheckoutProduct(
        variantId: Long,
        variant: ProductVariant?,
        product: Product?,
        quoted: Boolean,
    ) {
        if (variant?.status != ProductVariant.Status.ACTIVE ||
            product?.status != Product.Status.ACTIVE || product.deletedAt != null
        ) {
            if (quoted) throw CheckoutQuoteConflictException()
            if (variant == null) throw ResourceNotFoundException("SKU 不存在: $variantId")
            throw ResourceNotFoundException("SKU 不存在或已下架: $variantId")
        }
    }

    override fun listCustomer(customerId: Long, query: OrderPageQuery): Page<OrderView> {
        val pageable = pageRequest(query.page, query.size)
        val statuses = query.statuses ?: OrderStatus.entries
        if (statuses.isEmpty()) return Page.empty(pageable)
        return toViewPage(orderRepository.findCustomerHistory(customerId, statuses, pageable))
    }

    override fun getCustomer(customerId: Long, orderNo: String): OrderView {
        val order = findCustomerOrder(customerId, orderNo)
        return view(order)
    }

    @Transactional
    override fun saveShippingAddressAsDefault(customerId: Long, orderNo: String): DeliveryAddressItem {
        val order = findCustomerOrder(customerId, orderNo)
        if (order.status == OrderStatus.DELETED) throw OrderNotFoundException()
        val address = order.shippingAddress
        return userService.saveDefaultDeliveryAddress(
            customerId,
            DeliveryAddressItem(
                name = address.name,
                phone = address.phone,
                company = address.company,
                country = address.country,
                stateOrProvince = address.stateOrProvince,
                city = address.city,
                district = address.district,
                postalCode = address.postalCode,
                address1 = address.address1,
                address2 = address.address2,
                isDefault = true,
                deliveryInstructions = address.deliveryInstructions,
            ),
        ) ?: throw ResourceNotFoundException("用户不存在")
    }

    override fun getPayment(customerId: Long, orderNo: String): OrderPaymentView {
        val order = findCustomerOrder(customerId, orderNo)
        return OrderPaymentView(
            orderNo = order.orderNo,
            status = order.customerFacingStatus,
            paymentStatus = order.paymentStatus,
            checkoutSessionId = order.stripeCheckoutSessionId,
            expiresAt = order.expiresAt,
            paymentProvider = order.effectivePaymentProvider,
            currency = order.currency,
            providerTradeNo = order.alipayTradeNo ?: order.paymentIntentId,
            cancellationPending = order.paymentCancellationPending,
        )
    }

    @Transactional
    override fun refundCustomer(customerId: Long, orderNo: String, reason: String?, reasonDetail: String?): OrderView {
        val normalizedReason = normalizeReason(reason, required = false, maxLength = MAX_REFUND_REASON_LENGTH)
        val normalizedDetail = normalizeReason(reasonDetail, required = false, maxLength = MAX_REFUND_REASON_DETAIL_LENGTH)
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        if (order.status == OrderStatus.DELETED) throw OrderNotFoundException()
        if (order.customerId != customerId) throw ForbiddenException("只能操作自己的订单")
        if (order.shippedAt != null || order.deliveredAt != null) {
            throw OrderStatusException("只有未发货的已成功付款订单可以退款")
        }
        return requestRefund(
            order,
            normalizedReason,
            normalizedDetail,
            allowedStatuses = setOf(OrderStatus.PAID),
        )
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun queryCustomerRefund(customerId: Long, orderNo: String): OrderRefundView {
        val refund = paymentService.queryCustomerRefundStatus(customerId, orderNo)
        return OrderRefundView(
            orderNo = refund.orderNo,
            orderStatus = refund.orderStatus,
            paymentStatus = refund.paymentStatus,
            stripeRefundId = refund.stripeRefundId,
            providerRefundStatus = refund.providerRefundStatus,
            refundAmount = refund.refundAmount?.value,
            currency = refund.refundAmount?.currency,
            amountMatchesOrder = refund.amountMatchesOrder,
            refundedAmount = refund.refundedAmount,
            remainingRefundableAmount = refund.remainingRefundableAmount,
            refunds = refund.refunds,
            providerRefundId = refund.providerRefundId,
            paymentProvider = refund.paymentProvider,
        )
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun cancel(customerId: Long, orderNo: String, reason: String?): OrderView {
        val normalizedReason = normalizeReason(reason, required = false)
        var verifiedPayment = CheckoutPaymentReference(null, null)
        var blockedPayment: CheckoutPaymentReference? = null
        while (true) {
            var orderIdToVerify: Long? = null
            var paymentToVerify: CheckoutPaymentReference? = null
            var alipayOrderId: Long? = null
            val result = cancellationTransactions.execute {
                val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
                if (order.status == OrderStatus.DELETED) throw OrderNotFoundException()
                if (order.customerId != customerId) throw ForbiddenException("只能操作自己的订单")
                if (order.effectivePaymentProvider == "alipay") {
                    if (order.status == OrderStatus.CANCELLED) return@execute view(order)
                    if (order.status != OrderStatus.PENDING_PAYMENT) throw OrderStatusException("只有待支付订单可以取消")
                    alipayOrderId = requireNotNull(order.id)
                    return@execute null
                }
                if (order.paymentStatus == OrderPaymentStatus.PROCESSING) {
                    throw OrderStatusException("付款正在处理中，请等待支付渠道确认结果后再操作")
                }
                if (order.status == OrderStatus.CANCELLED) return@execute view(order)
                if (order.status != OrderStatus.PENDING_PAYMENT || order.paymentStatus != OrderPaymentStatus.PENDING_PAYMENT) {
                    throw OrderStatusException("只有待支付订单可以取消")
                }

                val orderId = requireNotNull(order.id)
                val payment = order.checkoutPaymentReference()
                if (payment == blockedPayment) {
                    throw OrderStatusException("Stripe 付款状态尚未确认，暂时无法取消订单")
                }
                if (payment != verifiedPayment) {
                    orderIdToVerify = orderId
                    paymentToVerify = payment
                    return@execute null
                }
                val changed = orderRepository.markCancelled(
                    orderId,
                    OrderStatus.PENDING_PAYMENT,
                    OrderStatus.CANCELLED,
                    clock.instant(),
                    normalizedReason,
                )
                if (changed == 0) throw OrderStatusException("只有待支付订单可以取消")
                publishOrderEvent(orderId, "CANCELLED")
                orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(orderId).forEach { item ->
                    if (productVariantRepository.restock(item.variantId, item.quantity) == 1) {
                        eventPublisher.recordStockMovement(order.orderNo, item.variantId, item.quantity, OrderStockMovementKind.ORDER_CANCELLATION)
                    } else {
                        eventPublisher.recordRestockReview(order, item)
                    }
                }
                paymentService.cancelOrRefund(order, "customer-cancel")
                view(reload(orderId))
            }
            if (result != null) return result
            alipayOrderId?.let { orderId ->
                if (!paymentService.cancelAlipayUnpaid(orderId, normalizedReason)) {
                    throw OrderStatusException("支付宝付款状态尚未确认，订单将在关单核验后更新")
                }
                return view(findCustomerOrder(customerId, orderNo))
            }

            val payment = requireNotNull(paymentToVerify)
            if (checkoutCancellationGuard.canRelease(requireNotNull(orderIdToVerify), payment.sessionId, payment.paymentIntentId)) {
                verifiedPayment = payment
            } else {
                blockedPayment = payment
            }
        }
    }

    @Transactional
    override fun complete(customerId: Long, orderNo: String): OrderEntity {
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        val customerStatus = order.customerFacingStatus
        if (customerStatus == OrderStatus.DELETED ||
            (order.status == OrderStatus.DELETED && order.customerId != customerId)
        ) throw OrderNotFoundException()
        if (order.customerId != customerId) throw ForbiddenException("只能操作自己的订单")
        if (customerStatus == OrderStatus.COMPLETED) return order
        if (order.paymentStatus == OrderPaymentStatus.REFUNDING) {
            throw OrderStatusException("订单退款处理中，暂时不能确认完成")
        }

        val orderId = requireNotNull(order.id)
        if (order.status == OrderStatus.DELETED) {
            if (order.paymentCancellationPending || order.hasUnverifiedAlipayRefundEvidence() ||
                order.alipayNoticePendingAt != null
            ) throw OrderStatusException("订单支付或退款尚未结算，暂时不能确认完成")
            order.deletedPreviousStatus = OrderStatus.COMPLETED
            publishOrderEvent(orderId, "COMPLETED")
            return order
        }
        if (
            orderRepository.transitionStatus(
                orderId,
                OrderStatus.DELIVERED,
                OrderStatus.COMPLETED,
            ) == 0
        ) {
            if (orderRepository.findStatusById(orderId) == OrderStatus.COMPLETED) {
                return reload(orderId)
            }
            throw OrderStatusException("只有已送达的订单可以确认完成")
        }
        publishOrderEvent(orderId, "COMPLETED")
        return reload(orderId)
    }

    override fun listAdmin(adminId: Long, query: AdminOrderQuery): Page<OrderView> {
        adminAccessService.requireAdmin(adminId)
        val pageable = pageRequest(query.page, query.size)
        val orders = orderRepository.findAllForAdmin(
            status = query.status,
            customerId = query.customerId,
            orderNo = query.orderNo?.trim()?.takeIf(String::isNotEmpty),
            pageable = pageable,
            fulfillmentPending = query.fulfillmentPending,
        )
        val capabilities = adminCapabilities(orders.content)
        return toViewPage(orders).map { view ->
            view.copy(adminCapabilities = capabilities.getValue(requireNotNull(view.order.id)))
        }
    }

    override fun getAdmin(adminId: Long, orderNo: String): AdminOrderDetails {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        val items = orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(requireNotNull(order.id))
        val itemIds = items.map { requireNotNull(it.id) }
        val allocatedQuantities = if (itemIds.isEmpty()) {
            emptyMap()
        } else {
            shipmentItemRepository.findActiveAllocations(itemIds).associate {
                it.orderItemId to it.allocatedQuantity.toInt()
            }
        }
        val capabilities = adminCapabilities(listOf(order)).getValue(requireNotNull(order.id))
        return AdminOrderDetails(order, items, allocatedQuantities, capabilities)
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun updateAdminStatus(adminId: Long, orderNo: String, status: OrderStatus): OrderEntity {
        adminAccessService.requireAdmin(adminId)
        if (status !in setOf(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID, OrderStatus.CANCELLED)) {
            throw ParamErrorException("Stripe 收款核对仅支持待付款、已支付或已取消状态")
        }
        val observed = paymentService.reconcileAdminPayment(adminId, orderNo)
        if (observed.orderStatus != status) {
            throw OrderStatusException("Stripe 核验结果与指定状态不一致，订单已按渠道实际结果同步")
        }
        return cancellationTransactions.execute { orderRepository.findByOrderNo(orderNo) }
            ?: throw OrderNotFoundException()
    }

    @Transactional
    override fun refund(adminId: Long, orderNo: String, reason: String?, reasonDetail: String?): OrderView {
        adminAccessService.requireAdmin(adminId)
        val normalizedReason = normalizeReason(reason, required = false, maxLength = MAX_REFUND_REASON_LENGTH)
        val normalizedDetail = normalizeReason(reasonDetail, required = false, maxLength = MAX_REFUND_REASON_DETAIL_LENGTH)
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        return requestRefund(
            order,
            normalizedReason,
            normalizedDetail,
            allowedStatuses = setOf(
                OrderStatus.PAID,
                OrderStatus.SHIPPED,
                OrderStatus.DELIVERED,
                OrderStatus.COMPLETED,
                OrderStatus.CANCELLED,
                OrderStatus.DELETED,
                OrderStatus.REFUNDED,
            ),
        )
    }

    private fun requestRefund(
        order: OrderEntity,
        reason: String?,
        reasonDetail: String?,
        allowedStatuses: Set<OrderStatus>,
    ): OrderView {
        val orderId = requireNotNull(order.id)
        val closed = order.status in setOf(OrderStatus.CANCELLED, OrderStatus.DELETED)
        val refunded = order.status == OrderStatus.REFUNDED
        val alipay = order.effectivePaymentProvider == "alipay"
        val errorMessage = if (allowedStatuses.size > 1) {
            "只有已收到付款且仍有可退款金额的订单，或退款补偿失败的取消、已删除订单可以退款"
        } else {
            "只有未发货的已成功付款订单可以退款"
        }
        if (order.paymentStatus == OrderPaymentStatus.REFUNDING) {
            val previousStatus = if (order.status == OrderStatus.REFUNDING) {
                order.refundPreviousStatus ?: when {
                    order.deliveredAt != null -> OrderStatus.DELIVERED
                    order.shippedAt != null -> OrderStatus.SHIPPED
                    else -> OrderStatus.PAID
                }
            } else order.status
            if (previousStatus !in allowedStatuses) throw OrderStatusException(errorMessage)
            val eventType = if (closed) "PAYMENT_CONFLICT_REFUND" else "PAYMENT_REFUND_REQUESTED"
            val latest = outboxEventRepository.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
                "ORDER", orderId, eventType,
            )
            // 补发耗尽的任务，保留原退款尝试和 Stripe 幂等键。订单行锁防止重复补发。
            if (latest != null && latest.status in PaymentTaskScope.failedStatuses) {
                paymentService.requestRefund(order)
            }
            return view(order)
        }
        val alipayRetry = alipay && order.paymentStatus == OrderPaymentStatus.REFUND_FAILED && order.refundAttemptKey != null
        if (alipayRetry && order.alipayRefundWindowClosed()) {
            throw OrderStatusException("支付宝退款窗口已关闭，请查询原退款单并人工处理")
        }
        if (alipay && !alipayRetry && (order.hasUnverifiedAlipayRefundEvidence() || order.alipayNoticePendingAt != null)) {
            throw OrderStatusException("订单存在待核验的支付宝通知或退款记录，请先完成资金核查")
        }
        val refundablePayment = (!refunded && order.paymentStatus in setOf(
            OrderPaymentStatus.PAID,
            OrderPaymentStatus.PARTIALLY_REFUNDED,
        )) || alipayRetry || (!alipay && (closed || refunded) && order.paymentStatus == OrderPaymentStatus.REFUND_FAILED)
        if (order.status !in allowedStatuses || !refundablePayment || order.refundedAmount >= order.totalAmount) {
            throw OrderStatusException(errorMessage)
        }

        // 调用方持有订单行锁。markRefunding 会先 flush 再 clear，必须在批量更新前保存本次退款快照。
        order.refundPreviousStatus = order.status
        if (!alipayRetry) order.refundPreviousPaymentStatus = order.paymentStatus
        if (!alipay || order.refundAttemptKey == null) {
            order.refundAttemptKey = UUID.randomUUID().toString()
        }
        if (alipay) {
            order.paymentRevision += 1
            order.alipayNextReconcileAt = null
        }
        order.stripeRefundId = null
        if (closed) order.paymentCancellationPending = true
        val changed = orderRepository.markRefunding(
            orderId,
            setOf(order.status),
            order.paymentStatus,
            if (closed || refunded) order.status else OrderStatus.REFUNDING,
            OrderPaymentStatus.REFUNDING,
            LocalDateTime.now(clock),
            reason,
            reason,
            reasonDetail,
        )
        if (changed == 0) {
            throw OrderStatusException("订单状态已发生变化，请刷新后重试")
        }
        // 批量更新已清空持久化上下文，排队时必须使用重新加载的履约状态和本次退款标识。
        val refunding = reload(orderId)
        paymentService.requestRefund(refunding)
        return view(refunding)
    }

    @Transactional
    override fun delete(adminId: Long, orderNo: String): OrderEntity {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        deletionBlockReason(order, permanent = false)?.let { throw OrderStatusException(it) }
        if (order.status == OrderStatus.DELETED) return order
        order.deletedPreviousStatus = order.status
        order.status = OrderStatus.DELETED
        return order
    }

    @Transactional
    override fun permanentlyDelete(adminId: Long, orderNo: String) {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        deletionBlockReason(order, permanent = true)?.let { throw OrderStatusException(it) }
        val orderId = requireNotNull(order.id)
        val orderIds = listOf(orderId)
        deletionRelationshipBlockReason(
            hasShipments = orderRepository.findIdsWithShipments(orderIds).isNotEmpty(),
            hasSupportTickets = orderRepository.findIdsWithSupportTickets(orderIds).isNotEmpty(),
            hasOpenInventoryReviews = orderRepository.findIdsWithOpenInventoryReviews(
                orderIds, PaymentInventoryReview.EVENT_TYPE,
            ).isNotEmpty(),
            hasUnclosedOrderMail = orderRepository.findIdsWithUnclosedOrderMail(orderIds).isNotEmpty(),
        )?.let { throw OrderStatusException(it) }
        orderItemRepository.deleteAllByOrderId(orderId)
        orderRepository.delete(order)
        orderRepository.flush()
    }

    private fun adminCapabilities(orders: List<OrderEntity>): Map<Long, AdminOrderCapabilities> {
        if (orders.isEmpty()) return emptyMap()
        val blockReasons = orders.associate { order ->
            requireNotNull(order.id) to deletionBlockReason(order, permanent = order.status == OrderStatus.DELETED)
        }
        val eligibleIds = orders.mapNotNull { order ->
            requireNotNull(order.id).takeIf { order.status == OrderStatus.DELETED && blockReasons[it] == null }
        }
        val pending = orderRepository.findFulfillmentPendingIds(blockReasons.keys).toSet()
        val withShipments = if (eligibleIds.isEmpty()) emptySet()
        else orderRepository.findIdsWithShipments(eligibleIds).toSet()
        val withSupportTickets = if (eligibleIds.isEmpty()) emptySet()
        else orderRepository.findIdsWithSupportTickets(eligibleIds).toSet()
        val withOpenInventoryReviews = if (eligibleIds.isEmpty()) emptySet()
        else orderRepository.findIdsWithOpenInventoryReviews(eligibleIds, PaymentInventoryReview.EVENT_TYPE).toSet()
        val withUnclosedOrderMail = if (eligibleIds.isEmpty()) emptySet()
        else orderRepository.findIdsWithUnclosedOrderMail(eligibleIds).toSet()
        return orders.associate { order ->
            val id = requireNotNull(order.id)
            val archived = order.status == OrderStatus.DELETED
            val reason = blockReasons[id] ?: deletionRelationshipBlockReason(
                hasShipments = id in withShipments,
                hasSupportTickets = id in withSupportTickets,
                hasOpenInventoryReviews = id in withOpenInventoryReviews,
                hasUnclosedOrderMail = id in withUnclosedOrderMail,
            )
            id to AdminOrderCapabilities(
                fulfillmentPending = id in pending,
                canDelete = !archived && reason == null,
                canPermanentlyDelete = archived && reason == null,
                deletionBlockReason = reason,
            )
        }
    }

    private fun deletionBlockReason(order: OrderEntity, permanent: Boolean): String? {
        if (permanent && order.status != OrderStatus.DELETED) return "只有已逻辑删除的订单才能永久删除"
        val cancelledOrLegacyDeleted = order.status == OrderStatus.CANCELLED ||
            (order.status == OrderStatus.DELETED && order.deletedPreviousStatus !in FULFILLED_STATUSES)
        val pendingCompensation = cancelledOrLegacyDeleted &&
            order.paymentStatus in setOf(OrderPaymentStatus.PAID, OrderPaymentStatus.PARTIALLY_REFUNDED)
        if (
            order.paymentCancellationPending || pendingCompensation || order.alipayNoticePendingAt != null ||
            order.hasUnverifiedAlipayRefundEvidence() ||
            order.paymentStatus in setOf(
                OrderPaymentStatus.PROCESSING,
                OrderPaymentStatus.REFUNDING,
                OrderPaymentStatus.REFUND_FAILED,
            )
        ) {
            return "订单支付或退款尚未结算，不能删除，请先完成资金处理"
        }
        if (!permanent) {
            return when (order.status) {
                OrderStatus.DELETED, OrderStatus.CANCELLED, OrderStatus.REFUNDED, OrderStatus.COMPLETED -> null
                OrderStatus.DELIVERED -> "已送达的订单需由顾客确认完成后才能归档"
                else -> "订单需先取消或完成履约才能删除"
            }
        }
        return when {
            order.deletedPreviousStatus in FULFILLED_STATUSES || order.refundPreviousStatus in FULFILLED_STATUSES ||
                order.shippedAt != null || order.deliveredAt != null -> "订单已有履约历史，不能永久删除"
            order.stripeCheckoutSessionId != null || order.paymentIntentId != null || order.stripeRefundId != null ||
                order.alipayStartedAt != null || order.alipayTradeNo != null ||
                order.alipayRefundObservedAt != null || order.alipayObservedRefundNo != null ||
                (order.paymentProvider == "alipay" && order.refundAttemptKey != null) ->
                "订单有关联渠道支付或退款记录，需保留用于资金对账"
            else -> null
        }
    }

    private fun deletionRelationshipBlockReason(
        hasShipments: Boolean,
        hasSupportTickets: Boolean,
        hasOpenInventoryReviews: Boolean,
        hasUnclosedOrderMail: Boolean,
    ): String? =
        when {
            hasShipments -> "订单仍有关联运单。请在运单管理中查看删除资格。已有发货、签收或远程面单证据的运单及关联订单需保留"
            hasSupportTickets -> "订单仍有关联售后工单，不能永久删除"
            hasOpenInventoryReviews -> "订单仍有待核查的库存差异，请先完成人工结案"
            hasUnclosedOrderMail -> "订单仍有未结案的付款或退款邮件，需保留至通知处理完成"
            else -> null
        }

    private fun consumeIssuedKey(customerId: Long, clientKey: String) {
        runCatching { orderIdempotencyKeyService.consume(customerId, clientKey) }
            .onFailure { logger.warn("Failed to consume issued idempotency key for user {}", customerId, it) }
    }

    /** 客户查询先走归属条件，必要时再区分跨用户订单和真正不存在的订单。 */
    private fun findCustomerOrder(customerId: Long, orderNo: String): OrderEntity {
        orderRepository.findByOrderNoAndCustomerId(orderNo, customerId)?.let { return it }
        val order = orderRepository.findByOrderNo(orderNo)
        if (order != null && order.status != OrderStatus.DELETED && order.customerId != customerId) {
            throw ForbiddenException("只能访问自己的订单")
        }
        throw OrderNotFoundException()
    }

    private fun enforceCreationWindow(customerId: Long) {
        val latestCreatedAt = orderRepository.findLatestCreationTime(customerId) ?: return
        val elapsedSeconds = java.time.Duration.between(latestCreatedAt, clock.instant()).seconds
        val windowSeconds = orderProperties.creationWindowMinutes * 60
        if (elapsedSeconds < windowSeconds) {
            throw OrderWindowLimitException(
                retryAfterSeconds = (windowSeconds - elapsedSeconds).coerceAtLeast(1),
                message = "距上次下单不足 ${orderProperties.creationWindowMinutes} 分钟，请稍后再试",
            )
        }
    }

    private fun normalizeReason(reason: String?, required: Boolean, maxLength: Int = MAX_REASON_LENGTH): String? {
        val normalized = reason?.trim()?.takeIf(String::isNotEmpty)
        if (required && normalized == null) {
            throw ParamErrorException("原因不能为空")
        }
        if (normalized != null && normalized.length > maxLength) {
            throw ParamErrorException("原因不能超过 $maxLength 个字符")
        }
        return normalized
    }

    private fun toViewPage(orders: Page<OrderEntity>): Page<OrderView> {
        if (orders.isEmpty) return PageImpl(emptyList(), orders.pageable, orders.totalElements)
        val orderIds = orders.content.map { requireNotNull(it.id) }
        val itemsByOrderId = orderItemRepository.findAllByOrderIds(orderIds)
            .groupBy { requireNotNull(it.order?.id) }
        val views = orders.content.map { order ->
            OrderView(order, itemsByOrderId[requireNotNull(order.id)].orEmpty())
        }
        return PageImpl(views, orders.pageable, orders.totalElements)
    }

    private fun view(order: OrderEntity): OrderView = OrderView(
        order = order,
        items = orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(requireNotNull(order.id)),
    )

    private fun reload(orderId: Long): OrderEntity =
        orderRepository.findById(orderId).orElseThrow { OrderNotFoundException() }

    private fun publishOrderEvent(orderId: Long, eventType: String) {
        eventPublisher.publishInTx("ORDER", orderId, eventType, "{\"orderId\":$orderId}")
    }

    private fun pageRequest(page: Int, size: Int): PageRequest {
        if (page < 0 || size !in 1..MAX_PAGE_SIZE) {
            throw ParamErrorException("分页参数无效")
        }
        return PageRequest.of(page, size)
    }

    private data class NormalizedLine(val variantId: Long, val quantity: Int)

    private companion object {
        val FULFILLED_STATUSES = setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED)
        const val MAX_ORDER_LINES = 10
        const val MAX_CLIENT_MESSAGE_LENGTH = 500
        const val MAX_REASON_LENGTH = 200
        const val MAX_REFUND_REASON_LENGTH = 64
        const val MAX_REFUND_REASON_DETAIL_LENGTH = 200
        const val MAX_PAGE_SIZE = 100
        val logger = LoggerFactory.getLogger(OrderServiceImpl::class.java)
    }
}
