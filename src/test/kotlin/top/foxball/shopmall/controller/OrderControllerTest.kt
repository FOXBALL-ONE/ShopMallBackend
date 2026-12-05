package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.NullSource
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import top.foxball.shopmall.entity.jdbc.DeliveryAddressItem
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.controller.admin.AdminOrderController
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.OrderSubmissionRejectedException
import top.foxball.shopmall.service.AdminOrderPaymentQuerySource
import top.foxball.shopmall.service.AdminOrderPaymentView
import top.foxball.shopmall.service.AdminOrderCapabilities
import top.foxball.shopmall.service.AdminOrderQuery
import top.foxball.shopmall.service.AdminOrderDetails
import top.foxball.shopmall.service.CheckoutAmounts
import top.foxball.shopmall.service.CheckoutCurrency
import top.foxball.shopmall.service.CheckoutQuote
import top.foxball.shopmall.service.CheckoutQuoteItem
import top.foxball.shopmall.service.CheckoutVariantOptions
import top.foxball.shopmall.service.OrderLineCommand
import top.foxball.shopmall.service.OrderCheckoutService
import top.foxball.shopmall.service.OrderCheckoutView
import top.foxball.shopmall.service.OrderPageQuery
import top.foxball.shopmall.service.OrderPaymentService
import top.foxball.shopmall.service.OrderService
import top.foxball.shopmall.service.OrderView
import top.foxball.shopmall.service.PlaceOrderCommand
import top.foxball.shopmall.service.QuoteOrderCommand
import top.foxball.shopmall.service.UserService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptSchedule
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptScheduleService
import top.foxball.shopmall.service.orderreceipt.OrderAutoReceiptWaitingReason
import top.foxball.shopmall.shared.IssuedKey
import top.foxball.shopmall.shared.OrderIdempotencyKeyService
import top.foxball.shopmall.shared.ResponseBuilder
import java.math.BigDecimal
import top.foxball.shopmall.service.payMent.PaymentAmount
import top.foxball.shopmall.service.payMent.PaymentProviderId
import top.foxball.shopmall.service.payMent.PaymentStatus
import java.time.LocalDateTime
import java.util.UUID

class OrderControllerTest {
    private lateinit var orderService: OrderService
    private lateinit var orderCheckoutService: OrderCheckoutService
    private lateinit var orderPaymentService: OrderPaymentService
    private lateinit var orderIdempotencyKeyService: OrderIdempotencyKeyService
    private lateinit var autoReceiptScheduleService: OrderAutoReceiptScheduleService
    private lateinit var userService: UserService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        orderService = mock(OrderService::class.java)
        orderCheckoutService = mock(OrderCheckoutService::class.java)
        orderPaymentService = mock(OrderPaymentService::class.java)
        orderIdempotencyKeyService = mock(OrderIdempotencyKeyService::class.java)
        autoReceiptScheduleService = mock(OrderAutoReceiptScheduleService::class.java)
        userService = mock(UserService::class.java)
        val customer = User(id = 7, username = "customer")
        `when`(userService.getUsernameById(7)).thenReturn("customer")
        `when`(userService.getUserByUsername("customer")).thenReturn(customer)
        `when`(userService.getUsernamesByIds(anyList())).thenReturn(mapOf(7L to "customer"))
        mockMvc = MockMvcBuilders.standaloneSetup(
            OrderController(
                orderService,
                orderCheckoutService,
                orderIdempotencyKeyService,
                autoReceiptScheduleService,
                ResponseBuilder(),
            ),
            AdminOrderController(orderService, orderPaymentService, userService, ResponseBuilder()),
        )
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .build()
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `place order ignores client supplied prices and returns server snapshot`() {
        authenticate(7L)
        val addressId = UUID.randomUUID()
        val expectedCommand = PlaceOrderCommand(
            items = listOf(OrderLineCommand(40, 1)),
            addressId = addressId,
            clientMessage = "front door",
        )
        `when`(orderService.placeOrder(7L, expectedCommand, "idem-1")).thenReturn(orderView())

        mockMvc.perform(
            post("/api/orders")
                .header("Idempotency-Key", "idem-1")
                .param("variant_ids", "40")
                .param("quantities", "1")
                .param("address_id", addressId.toString())
                .param("client_message", "front door"),
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.currency").value("USD"))
            .andExpect(jsonPath("$.data.payment_provider").value("stripe"))
            .andExpect(jsonPath("$.data.items[0].unit_price").value(29.99))

        verify(orderService).placeOrder(7L, expectedCommand, "idem-1")
    }

    @Test
    fun `replaying a completed archived order returns the same status as customer detail`() {
        authenticate(7L)
        val addressId = UUID.randomUUID()
        val command = PlaceOrderCommand(items = listOf(OrderLineCommand(40, 1)), addressId = addressId)
        val view = orderView().also {
            it.order.status = OrderStatus.DELETED
            it.order.deletedPreviousStatus = OrderStatus.COMPLETED
            it.order.paymentStatus = OrderPaymentStatus.PAID
        }
        `when`(orderService.placeOrder(7L, command, "archived-order-key")).thenReturn(view)
        `when`(orderService.getCustomer(7L, view.order.orderNo)).thenReturn(view)

        mockMvc.perform(get("/api/orders/${view.order.orderNo}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("COMPLETED"))
        mockMvc.perform(
            post("/api/orders")
                .header("Idempotency-Key", "archived-order-key")
                .param("variant_ids", "40")
                .param("quantities", "1")
                .param("address_id", addressId.toString()),
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.order_no").value(view.order.orderNo))
            .andExpect(jsonPath("$.data.status").value("COMPLETED"))
            .andExpect(jsonPath("$.data.payment_status").value("PAID"))
    }

    @Test
    fun `matching terminal submission replay exposes an explicit conflict error`() {
        authenticate(7L)
        val addressId = UUID.randomUUID()
        val command = PlaceOrderCommand(items = listOf(OrderLineCommand(40, 1)), addressId = addressId)
        val reason = "收货地址不存在"
        `when`(orderService.placeOrder(7L, command, "terminal-key")).thenThrow(OrderSubmissionRejectedException(reason))

        mockMvc.perform(
            post("/api/orders")
                .header("Idempotency-Key", "terminal-key")
                .param("variant_ids", "40")
                .param("quantities", "1")
                .param("address_id", addressId.toString()),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.data.error").value("ORDER_SUBMISSION_REJECTED"))
            .andExpect(jsonPath("$.message").value(reason))
    }

    @Test
    fun `quote returns CNY line amounts and authoritative SKU options`() {
        authenticate(7L)
        val addressId = UUID.randomUUID()
        val quoteId = UUID.randomUUID()
        val command = QuoteOrderCommand(listOf(OrderLineCommand(40, 2)), addressId, "CNY", mobile = true)
        val total = BigDecimal("14.04")
        `when`(orderService.quoteOrder(7L, command)).thenReturn(
            CheckoutQuote(
                quoteId,
                CheckoutCurrency.CNY,
                CheckoutAmounts(total, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, total),
                LocalDateTime.parse("2026-11-22T03:05:00"),
                CheckoutCurrency.entries,
                listOf(
                    CheckoutQuoteItem(
                        40,
                        2,
                        BigDecimal("7.02"),
                        total,
                        CheckoutVariantOptions("SWIM-40", "Blue", "S/M", mapOf("top_size" to "S", "bottom_size" to "M")),
                    ),
                ),
            ),
        )

        mockMvc.perform(
            post("/api/orders/quote")
                .param("variant_ids", "40")
                .param("quantities", "2")
                .param("address_id", addressId.toString())
                .param("currency", "CNY")
                .param("mobile", "true"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.quote_id").value(quoteId.toString()))
            .andExpect(jsonPath("$.data.currency").value("CNY"))
            .andExpect(jsonPath("$.data.payment_provider").value("alipay"))
            .andExpect(jsonPath("$.data.expires_at").value("2026-11-22T03:05:00"))
            .andExpect(jsonPath("$.data.available_options[0].payment_provider").value("stripe"))
            .andExpect(jsonPath("$.data.items[0].variant_id").value(40))
            .andExpect(jsonPath("$.data.items[0].unit_price").value(7.02))
            .andExpect(jsonPath("$.data.items[0].sku").value("SWIM-40"))
            .andExpect(jsonPath("$.data.items[0].color").value("Blue"))
            .andExpect(jsonPath("$.data.items[0].size").value("S/M"))
            .andExpect(jsonPath("$.data.items[0].variant_attributes[0].code").value("top_size"))
            .andExpect(jsonPath("$.data.items[0].variant_attributes[0].value").value("S"))
            .andExpect(jsonPath("$.data.items[0].variant_attributes[1].code").value("bottom_size"))
            .andExpect(jsonPath("$.data.items[0].variant_attributes[1].value").value("M"))
            .andExpect(jsonPath("$.data.total_amount").value(14.04))
    }

    @Test
    fun `place order without a server issued idempotency key is rejected`() {
        authenticate(7L)

        mockMvc.perform(
            post("/api/orders")
                .param("variant_ids", "40")
                .param("quantities", "1")
                .param("address_id", UUID.randomUUID().toString()),
        )
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `open checkout without an idempotency key returns the server generated redirect URL`() {
        authenticate(7L)
        `when`(orderCheckoutService.openCheckout(7L, "ORD-API-1")).thenReturn(
            OrderCheckoutView(
                orderNo = "ORD-API-1",
                status = OrderStatus.PENDING_PAYMENT,
                checkoutUrl = "https://checkout.stripe.com/c/pay/cs_test_123",
                expiresAt = java.time.Instant.parse("2026-07-27T10:30:00Z"),
            ),
        )

        mockMvc.perform(post("/api/orders/ORD-API-1/checkout"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.status").value("PENDING_PAYMENT"))
            .andExpect(jsonPath("$.data.checkout_url").value("https://checkout.stripe.com/c/pay/cs_test_123"))

        verify(orderCheckoutService).openCheckout(7L, "ORD-API-1")
    }

    @Test
    fun `issuing an idempotency key returns the issued key and expiry`() {
        authenticate(7L)
        val expiresAt = java.time.Instant.parse("2026-07-27T10:40:00Z")
        `when`(orderIdempotencyKeyService.issue(7L))
            .thenReturn(IssuedKey("issued-key-1", expiresAt))

        mockMvc.perform(post("/api/orders/idempotency-keys"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.idempotency_key").value("issued-key-1"))
            .andExpect(jsonPath("$.data.expires_at").value("2026-07-27T10:40:00Z"))

        verify(orderIdempotencyKeyService).issue(7L)
    }

    @Test
    fun `invalid order parameters are rejected before service invocation`() {
        authenticate(7L)

        mockMvc.perform(
            post("/api/orders")
                .header("Idempotency-Key", "idem-invalid")
                .param("variant_ids", "40")
                .param("quantities", "100")
                .param("address_id", UUID.randomUUID().toString()),
        )
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `customer detail keeps non-owned orders indistinguishable from missing orders`() {
        authenticate(7L)
        `when`(orderService.getCustomer(7L, "ORD-HIDDEN")).thenThrow(OrderNotFoundException())

        mockMvc.perform(get("/api/orders/ORD-HIDDEN"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.message").value("订单不存在"))

        verifyNoInteractions(autoReceiptScheduleService)
    }

    @Test
    fun `customer list binds multiple statuses and includes refund history`() {
        authenticate(7L)
        val view = orderView().also {
            it.order.status = OrderStatus.PAID
            it.order.paymentStatus = OrderPaymentStatus.PAID
            it.order.refundAttemptKey = "failed-refund-attempt"
        }
        val requested = OrderPageQuery(1, 1, setOf(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID))
        `when`(orderService.listCustomer(7L, requested)).thenReturn(PageImpl(listOf(view), PageRequest.of(1, 1), 2))
        `when`(orderService.listCustomer(7L, requested.copy(page = 2)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(2, 1), 2))
        `when`(orderService.listCustomer(7L, OrderPageQuery(0, 25))).thenReturn(PageImpl(listOf(view)))

        mockMvc.perform(get("/api/orders").param("status", "PENDING_PAYMENT,PAID").param("page", "2").param("size", "1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.pagination.count").value(2))
            .andExpect(jsonPath("$.data.list[0].status").value("PAID"))
            .andExpect(jsonPath("$.data.list[0].has_refund_history").value(true))
        mockMvc.perform(get("/api/orders").param("status", "PENDING_PAYMENT,PAID").param("page", "3").param("size", "1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.list").isEmpty)
            .andExpect(jsonPath("$.data.pagination.count").value(2))
        mockMvc.perform(get("/api/orders")).andExpect(status().isOk)
        mockMvc.perform(get("/api/orders").param("status", "PAID,unknown")).andExpect(status().isBadRequest)

        verifyNoInteractions(autoReceiptScheduleService)
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(OrderAutoReceiptWaitingReason::class)
    fun `customer detail exposes earliest auto receipt and any waiting reason`(reason: OrderAutoReceiptWaitingReason?) {
        authenticate(7L)
        val view = orderView().also {
            it.order.status = OrderStatus.SHIPPED
            it.order.paymentStatus = OrderPaymentStatus.PAID
        }
        val earliestAt = LocalDateTime.parse("2026-12-19T13:14:15.123456")
        `when`(orderService.getCustomer(7L, view.order.orderNo)).thenReturn(view)
        `when`(autoReceiptScheduleService.scheduleFor(view.order)).thenReturn(
            OrderAutoReceiptSchedule(earliestAt = earliestAt, waitingReason = reason),
        )

        val result = mockMvc.perform(get("/api/orders/${view.order.orderNo}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.auto_receipt_earliest_at").value("2026-12-19T13:14:15.123456"))
        if (reason == null) {
            result.andExpect(jsonPath("$.data.auto_receipt_waiting_reason").doesNotExist())
        } else {
            result.andExpect(jsonPath("$.data.auto_receipt_waiting_reason").value(reason.name))
        }
    }

    @Test
    fun `customer detail exposes original fulfillment status on archive`() {
        authenticate(7L)
        val view = orderView().also {
            it.order.status = OrderStatus.DELETED
            it.order.deletedPreviousStatus = OrderStatus.DELIVERED
        }
        `when`(orderService.getCustomer(7L, view.order.orderNo)).thenReturn(view)

        mockMvc.perform(get("/api/orders/${view.order.orderNo}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("DELIVERED"))
            .andExpect(jsonPath("$.data.has_refund_history").value(false))
            .andExpect(jsonPath("$.data.auto_receipt_earliest_at").doesNotExist())
            .andExpect(jsonPath("$.data.auto_receipt_waiting_reason").doesNotExist())
    }

    @Test
    fun `customer can set an order shipping address as default`() {
        authenticate(7L)
        val addressId = UUID.randomUUID()
        `when`(orderService.saveShippingAddressAsDefault(7L, "ORD-API-1")).thenReturn(
            DeliveryAddressItem(
                id = addressId,
                name = "API User",
                phone = "+14155550123",
                country = "US",
                city = "Austin",
                address1 = "1 Main St",
                isDefault = true,
            ),
        )

        mockMvc.perform(post("/api/orders/ORD-API-1/shipping-address/default"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(addressId.toString()))
            .andExpect(jsonPath("$.data.address_line1").value("1 Main St"))
            .andExpect(jsonPath("$.data.is_default").value(true))

        verify(orderService).saveShippingAddressAsDefault(7L, "ORD-API-1")
    }

    @Test
    fun `customer can cancel an order without a reason`() {
        authenticate(7L)
        `when`(orderService.cancel(7L, "ORD-API-1", null)).thenReturn(orderView())

        mockMvc.perform(post("/api/orders/ORD-API-1/cancel"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))

        verify(orderService).cancel(7L, "ORD-API-1", null)
    }

    @Test
    fun `customer can confirm a delivered order as completed`() {
        authenticate(7L)
        `when`(orderService.complete(7L, "ORD-API-1")).thenReturn(
            OrderEntity(id = 10, orderNo = "ORD-API-1", customerId = 7, status = OrderStatus.COMPLETED),
        )

        mockMvc.perform(post("/api/orders/ORD-API-1/complete"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(10))
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.status").value("COMPLETED"))

        verify(orderService).complete(7L, "ORD-API-1")
    }

    @Test
    fun `admin list forwards pagination and filters`() {
        authenticate(99L)
        val capabilities = AdminOrderCapabilities(fulfillmentPending = true, deletionBlockReason = "订单需先完成履约")
        val page = PageImpl(listOf(orderView().copy(adminCapabilities = capabilities)), PageRequest.of(0, 5), 6)
        val expectedQuery = AdminOrderQuery(0, 5, OrderStatus.SHIPPED, 7, "ORD-API", fulfillmentPending = true)
        `when`(orderService.listAdmin(99L, expectedQuery)).thenReturn(page)

        mockMvc.perform(
            get("/admin/api/orders")
                .param("page", "1")
                .param("size", "5")
                .param("status", "SHIPPED")
                .param("customer_username", "customer")
                .param("order_no", "ORD-API")
                .param("fulfillment_pending", "true"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.pagination.count").value(2))
            .andExpect(jsonPath("$.data.list[0].order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.list[0].customer_username").value("customer"))
            .andExpect(jsonPath("$.data.list[0].fulfillment_pending").value(true))
            .andExpect(jsonPath("$.data.list[0].can_delete").value(false))
            .andExpect(jsonPath("$.data.list[0].can_permanently_delete").value(false))
            .andExpect(jsonPath("$.data.list[0].deletion_block_reason").value("订单需先完成履约"))

        verify(orderService).listAdmin(99L, expectedQuery)
    }

    @Test
    fun `admin detail exposes address and fulfillment allocation`() {
        authenticate(99L)
        val view = orderView()
        view.order.stripeCheckoutSessionId = "cs_test_123"
        view.order.status = OrderStatus.COMPLETED
        view.order.paymentReconcileError = "PROVIDER_TIMEOUT"
        `when`(orderService.getAdmin(99L, "ORD-API-1")).thenReturn(
            AdminOrderDetails(view.order, view.items, mapOf(30L to 1), AdminOrderCapabilities(canDelete = true)),
        )

        mockMvc.perform(get("/admin/api/orders/ORD-API-1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.customer_username").value("customer"))
            .andExpect(jsonPath("$.data.shipping_address.address1").value("1 Main St"))
            .andExpect(jsonPath("$.data.stripe_checkout_session_id").value("cs_test_123"))
            .andExpect(jsonPath("$.data.payment_reconcile_error").value("PROVIDER_TIMEOUT"))
            .andExpect(jsonPath("$.data.items[0].allocated").value(true))
            .andExpect(jsonPath("$.data.items[0].allocated_quantity").value(1))
            .andExpect(jsonPath("$.data.items[0].remaining_quantity").value(0))
            .andExpect(jsonPath("$.data.fulfillment_pending").value(false))
            .andExpect(jsonPath("$.data.can_delete").value(true))
            .andExpect(jsonPath("$.data.can_permanently_delete").value(false))
            .andExpect(jsonPath("$.data.deletion_block_reason").hasJsonPath())

        verify(orderService).getAdmin(99L, "ORD-API-1")
    }

    @Test
    fun `admin can manually query Stripe payment status`() {
        authenticate(99L)
        `when`(orderPaymentService.queryAdminPaymentStatus(99L, "ORD-API-1")).thenReturn(
            AdminOrderPaymentView(
                orderNo = "ORD-API-1",
                orderStatus = OrderStatus.PENDING_PAYMENT,
                provider = PaymentProviderId("stripe"),
                providerStatus = PaymentStatus.SUCCEEDED,
                querySource = AdminOrderPaymentQuerySource.PAYMENT_INTENT,
                paymentIntentId = "pi_test_123",
                checkoutSessionId = "cs_test_123",
                paymentIntentStatus = "succeeded",
                checkoutSessionStatus = null,
                checkoutPaymentStatus = null,
                amount = PaymentAmount(BigDecimal("29.99"), "USD"),
                amountMatchesOrder = true,
                failureCode = null,
                failureMessage = null,
            ),
        )

        mockMvc.perform(post("/admin/api/orders/ORD-API-1/payment-status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.provider").value("stripe"))
            .andExpect(jsonPath("$.data.provider_status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.data.query_source").value("PAYMENT_INTENT"))
            .andExpect(jsonPath("$.data.amount").value(29.99))
            .andExpect(jsonPath("$.data.amount_matches_order").value(true))

        verify(orderPaymentService).queryAdminPaymentStatus(99L, "ORD-API-1")
        verify(orderPaymentService, never()).reconcileAdminPayment(99L, "ORD-API-1")
    }

    @Test
    fun `admin can reconcile Stripe collection without sending an order status`() {
        authenticate(99L)
        `when`(orderPaymentService.reconcileAdminPayment(99L, "ORD-API-1")).thenReturn(
            AdminOrderPaymentView(
                orderNo = "ORD-API-1",
                orderStatus = OrderStatus.PAID,
                paymentStatus = OrderPaymentStatus.PAID,
                provider = PaymentProviderId("stripe"),
                providerStatus = PaymentStatus.SUCCEEDED,
                querySource = AdminOrderPaymentQuerySource.PAYMENT_INTENT,
                paymentIntentId = "pi_test_123",
                checkoutSessionId = "cs_test_123",
                paymentIntentStatus = "succeeded",
                checkoutSessionStatus = "complete",
                checkoutPaymentStatus = "paid",
                amount = PaymentAmount(BigDecimal("29.99"), "USD"),
                amountMatchesOrder = true,
                failureCode = null,
                failureMessage = null,
            ),
        )

        mockMvc.perform(post("/admin/api/orders/ORD-API-1/reconcile-payment"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.order_status").value("PAID"))
            .andExpect(jsonPath("$.data.payment_status").value("PAID"))
            .andExpect(jsonPath("$.data.payment_intent_id").value("pi_test_123"))
            .andExpect(jsonPath("$.data.amount_matches_order").value(true))

        verify(orderPaymentService).reconcileAdminPayment(99L, "ORD-API-1")
        verify(orderService, never()).updateAdminStatus(99L, "ORD-API-1", OrderStatus.PAID)
    }

    @Test
    fun `legacy status endpoint returns the settled payment state`() {
        authenticate(99L)
        val updated = OrderEntity(
            id = 10,
            orderNo = "ORD-API-1",
            customerId = 7,
            status = OrderStatus.PAID,
            paymentStatus = OrderPaymentStatus.PAID,
        )
        `when`(orderService.updateAdminStatus(99L, "ORD-API-1", OrderStatus.PAID)).thenReturn(updated)

        mockMvc.perform(
            post("/admin/api/orders/ORD-API-1/status")
                .param("status", "PAID"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(10))
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.status").value("PAID"))
            .andExpect(jsonPath("$.data.payment_status").value("PAID"))

        verify(orderService).updateAdminStatus(99L, "ORD-API-1", OrderStatus.PAID)
    }

    @Test
    fun `legacy status endpoint reports a conflict when Stripe cannot verify collection`() {
        authenticate(99L)
        `when`(orderService.updateAdminStatus(99L, "ORD-API-1", OrderStatus.PAID))
            .thenThrow(OrderStatusException("订单尚未创建 Stripe 支付记录"))

        mockMvc.perform(post("/admin/api/orders/ORD-API-1/status").param("status", "PAID"))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.message").value("订单尚未创建 Stripe 支付记录"))
    }

    @Test
    fun `admin refund relies on the transactional outbox`() {
        authenticate(99L)
        val order = OrderEntity(
            id = 10,
            orderNo = "ORD-API-1",
            customerId = 7,
            status = OrderStatus.REFUNDING,
            paymentStatus = OrderPaymentStatus.REFUNDING,
        )
        `when`(orderService.refund(99L, "ORD-API-1", "duplicate charge"))
            .thenReturn(OrderView(order, emptyList()))

        mockMvc.perform(
            post("/admin/api/orders/ORD-API-1/refund")
                .param("reason", "duplicate charge"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.status").value("REFUNDING"))
            .andExpect(jsonPath("$.data.payment_status").value("REFUNDING"))

        verify(orderService).refund(99L, "ORD-API-1", "duplicate charge")
        verify(orderPaymentService, never()).reconcileRequestedRefund(10)
    }

    @Test
    fun `admin deletion reports logical deletion`() {
        authenticate(99L)
        `when`(orderService.delete(99L, "ORD-API-1")).thenReturn(
            OrderEntity(orderNo = "ORD-API-1", status = OrderStatus.DELETED),
        )

        mockMvc.perform(delete("/admin/api/orders/ORD-API-1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.status").value("DELETED"))

        verify(orderService).delete(99L, "ORD-API-1")
    }

    @Test
    fun `admin permanent deletion uses explicit endpoint`() {
        authenticate(99L)

        mockMvc.perform(delete("/admin/api/orders/ORD-API-1/permanent"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.order_no").value("ORD-API-1"))
            .andExpect(jsonPath("$.data.physically_deleted").value(true))

        verify(orderService).permanentlyDelete(99L, "ORD-API-1")
    }

    private fun authenticate(userId: Long) {
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = TestingAuthenticationToken(userId, null)
        SecurityContextHolder.setContext(context)
    }

    private fun orderView(): OrderView {
        val order = OrderEntity(
            id = 10,
            orderNo = "ORD-API-1",
            customerId = 7,
            status = OrderStatus.PENDING_PAYMENT,
            itemsSubtotal = BigDecimal("29.99"),
            totalAmount = BigDecimal("29.99"),
            paymentIntentId = "pi_123",
            shippingAddress = OrderShippingAddress(
                name = "API User",
                phone = "+14155550123",
                country = "US",
                city = "Austin",
                address1 = "1 Main St",
            ),
        )
        return OrderView(
            order = order,
            items = listOf(
                OrderItem(
                    id = 30,
                    order = order,
                    productId = 40,
                    variantId = 400,
                    sku = "TEST-SKU-400",
                    productSnapshot = "{\"name\":\"Snapshot\"}",
                    unitPrice = BigDecimal("29.99"),
                    quantity = 1,
                    lineTotal = BigDecimal("29.99"),
                ),
            ),
        )
    }
}
