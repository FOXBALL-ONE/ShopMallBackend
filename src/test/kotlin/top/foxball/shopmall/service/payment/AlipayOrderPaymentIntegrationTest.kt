package top.foxball.shopmall.service.payment

import com.alipay.api.AlipayClient
import com.alipay.api.internal.util.AlipaySignature
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.PageRequest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.controller.AlipayWebhookController
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Role
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.repository.AlipayWebhookEventRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.PaymentTaskReplayAuditRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.OrderStockMovement
import top.foxball.shopmall.service.PaymentTaskScope
import top.foxball.shopmall.service.PaymentTaskService
import top.foxball.shopmall.service.PaymentSettlementEvidence
import top.foxball.shopmall.service.SettlementService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService.UnpaidChannelResult
import top.foxball.shopmall.service.impl.PaymentInventoryService
import top.foxball.shopmall.service.impl.PaymentTaskServiceImpl
import top.foxball.shopmall.service.impl.hasAlipayShipmentFundingHold
import top.foxball.shopmall.service.payMent.alipay.AlipayGateway
import top.foxball.shopmall.service.payMent.alipay.AlipayGatewayException
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundQuery
import top.foxball.shopmall.service.payMent.alipay.AlipayRefundRejectedException
import top.foxball.shopmall.service.payMent.alipay.AlipayTrade
import java.math.BigDecimal
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper

@DataJpaTest(properties = ["alipay.app-id=2026112200000001", "alipay.seller-id=2088000000000001"])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ActiveProfiles("test")
@Import(
    AlipayOrderPaymentService::class,
    AdminAccessService::class,
    PaymentInventoryService::class,
    PaymentTaskServiceImpl::class,
    SettlementService::class,
    DomainEventPublisher::class,
    AlipayOrderPaymentIntegrationTest.Configuration::class,
)
class AlipayOrderPaymentIntegrationTest @Autowired constructor(
    private val payments: AlipayOrderPaymentService,
    private val orders: OrderRepository,
    private val notices: AlipayWebhookEventRepository,
    private val variants: ProductVariantRepository,
    private val outbox: OutboxEventRepository,
    private val items: OrderItemRepository,
    private val users: UserRepository,
    private val entityManager: EntityManager,
    private val paymentTasks: PaymentTaskService,
    private val audits: PaymentTaskReplayAuditRepository,
    private val settlement: SettlementService,
    transactionManager: PlatformTransactionManager,
) {
    @MockitoBean
    private lateinit var gateway: AlipayGateway

    @MockitoBean
    private lateinit var carrierRegistry: CarrierRegistry

    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `successful notified payment and delayed query produce one collection and one inventory change`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val webhook = notification(order)
        val queryStarted = CountDownLatch(1)
        val queryMayReturn = CountDownLatch(1)
        `when`(gateway.verifyNotification(webhook)).thenReturn(true)
        `when`(gateway.query(order.orderNo)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            queryStarted.countDown()
            assertTrue(queryMayReturn.await(10, TimeUnit.SECONDS))
            trade(order, "TRADE_SUCCESS")
        }
        Executors.newSingleThreadExecutor().use { executor ->
            val query = executor.submit { payments.reconcile(orderId) }
            try {
                assertTrue(queryStarted.await(10, TimeUnit.SECONDS))
                assertTrue(payments.acceptWebhook(webhook))
                assertTrue(payments.acceptWebhook(webhook))
            } finally {
                queryMayReturn.countDown()
            }
            query.get(10, TimeUnit.SECONDS)
        }
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PAID, current.status)
        assertEquals(OrderPaymentStatus.PAID, current.paymentStatus)
        assertEquals(tradeNo(order), current.alipayTradeNo)
        assertEquals(1L, variants.findById(variantId).orElseThrow().salesVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").size)
        assertTrue(notices.existsById("$APP_ID:${order.orderNo}"))
    }

    @Test
    fun `RSA2 form notification rejects tampering and concurrent retries collect only once`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val sign = verifySignedForms()
        val fields = notification(order) - setOf("sign", "sign_type")
        val original = sign(fields + ("notify_time" to "2026-11-22 12:00:00"))
        val retry = sign(fields + ("notify_time" to "2026-11-22 12:00:10"))
        assertEquals("failure", formWebhook(original + ("total_amount" to "1.00")))
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, orders.findById(orderId).orElseThrow().paymentStatus)

        Executors.newFixedThreadPool(2).use { executor ->
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val calls = listOf(original, retry).map { body ->
                executor.submit<String?> {
                    ready.countDown()
                    assertTrue(start.await(10, TimeUnit.SECONDS))
                    formWebhook(body)
                }
            }
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS))
            } finally {
                start.countDown()
            }
            calls.forEach { assertEquals("success", it.get(10, TimeUnit.SECONDS)) }
        }

        assertEquals("failure", formWebhook(sign(fields + ("trade_status" to "TRADE_CLOSED"))))
        assertEquals(OrderPaymentStatus.PAID, orders.findById(orderId).orElseThrow().paymentStatus)
        assertEquals(1L, variants.findById(variantId).orElseThrow().salesVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").size)
    }

    @Test
    fun `closed notification with receipt amount prevents a stale success from starting compensation`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val sign = verifySignedForms()
        val fields = notification(order) - setOf("sign", "sign_type")
        `when`(gateway.query(order.orderNo)).thenReturn(null)
        payments.confirmExpiredUnpaid(adminId(), order.orderNo, UnpaidChannelResult.TRADE_NOT_EXIST, ABSENCE_EVIDENCE)

        val closed = sign(fields + mapOf(
            "notify_id" to "${order.orderNo}-closed",
            "trade_status" to "TRADE_CLOSED",
            "receipt_amount" to order.totalAmount.toPlainString(),
        ))
        assertEquals("success", formWebhook(closed))
        assertEquals("success", formWebhook(sign(fields)))
        assertEquals("success", formWebhook(closed))

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.CANCELLED, current.paymentStatus)
        assertNotNull(current.alipayRefundObservedAt)
        assertNotNull(current.alipayNoticePendingAt)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAYMENT_CONFLICT_REFUND").isEmpty())
    }

    @Test
    fun `websocket trade message collects payment once and is idempotent by msgId`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val msgId = "2026112200000000msg01"
        val bizContent = """{"app_id":"$APP_ID","seller_id":"$SELLER_ID","out_trade_no":"${order.orderNo}",""" +
            """"trade_no":"${tradeNo(order)}","trade_status":"TRADE_SUCCESS",""" +
            """"total_amount":"${order.totalAmount.toPlainString()}","receipt_currency_type":"A"}"""
        assertTrue(payments.acceptTradeMessage(msgId, bizContent))
        // 重复投递（SDK 不保证不重复）按 msgId 幂等，不得重复入账。
        assertTrue(payments.acceptTradeMessage(msgId, bizContent))
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PAID, current.status)
        assertEquals(OrderPaymentStatus.PAID, current.paymentStatus)
        assertEquals(tradeNo(order), current.alipayTradeNo)
        assertEquals(1L, variants.findById(variantId).orElseThrow().salesVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").size)
        assertTrue(notices.existsById("$APP_ID:msg:$msgId"))
    }

    @Test
    fun `websocket trade message with mismatching amount cannot change order`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val bizContent = """{"app_id":"$APP_ID","seller_id":"$SELLER_ID","out_trade_no":"${order.orderNo}",""" +
            """"trade_no":"${tradeNo(order)}","trade_status":"TRADE_SUCCESS","total_amount":"50.01"}"""
        assertFalse(payments.acceptTradeMessage("2026112200000000msg02", bizContent))
        assertFalse(notices.existsById("$APP_ID:msg:2026112200000000msg02"))
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.findStatusById(orderId))
    }

    @Test
    fun `signed mismatching notices cannot change order and query can recover missing notification`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val wrongAmount = notification(order) + ("total_amount" to "50.01")
        val wrongSeller = notification(order) + ("seller_id" to "different")
        `when`(gateway.verifyNotification(wrongAmount)).thenReturn(true)
        `when`(gateway.verifyNotification(wrongSeller)).thenReturn(true)
        assertFalse(payments.acceptWebhook(wrongAmount))
        assertFalse(payments.acceptWebhook(wrongSeller))
        assertFalse(notices.existsById("$APP_ID:${order.orderNo}"))
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.findStatusById(orderId))
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_FINISHED"))
        payments.reconcile(orderId)
        assertEquals(OrderStatus.PAID, orders.findStatusById(orderId))
    }

    @Test
    fun `not found before deadline keeps stock frozen and paid after cancel request is collected`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(null)
        assertFalse(payments.cancelUnpaid(orderId, "CHANGE_CURRENCY", timeout = false))
        assertTrue(orders.findById(orderId).orElseThrow().paymentCancellationPending)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))
        payments.reconcile(orderId)
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PAID, current.status)
        assertFalse(current.paymentCancellationPending)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `first full refund preserves inventory and reports a verified or undated Alipay receipt`(hasPaidAt: Boolean) {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val paymentNotice = notification(order)
        val refundNotice = paymentNotice + mapOf(
            "notify_id" to "${order.orderNo}-refund",
            "out_biz_no" to "merchant-refund",
            "gmt_refund" to "2026-11-22 12:00:00",
            "trade_status" to "TRADE_CLOSED",
        )
        `when`(gateway.verifyNotification(refundNotice)).thenReturn(true)
        `when`(gateway.verifyNotification(paymentNotice)).thenReturn(true)
        assertTrue(payments.acceptWebhook(refundNotice))
        assertTrue(payments.acceptWebhook(paymentNotice))
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.findStatusById(orderId))
        val paidAt = LocalDateTime.ofInstant(START.minus(Duration.ofDays(1)), ZoneOffset.UTC)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED").copy(paidAt = paidAt.takeIf { hasPaidAt }))
        `when`(gateway.queryRefund(order.orderNo, "merchant-refund", tradeNo(order)))
            .thenReturn(AlipayRefundQuery.Confirmed(order.totalAmount))

        payments.reconcile(orderId)
        payments.reconcile(orderId)

        assertEquals(OrderStatus.REFUNDED, orders.findStatusById(orderId))
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(0L, variants.findById(variantId).orElseThrow().salesVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").isEmpty())
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUND_CONFIRMED").size)
        assertNull(orders.findById(orderId).orElseThrow().paidAt)
        val receiptType = if (hasPaidAt) PaymentSettlementEvidence.RECEIPT else PaymentSettlementEvidence.UNDATED_RECEIPT
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, receiptType).size)
        val day = if (hasPaidAt) paidAt.toLocalDate() else START.atOffset(ZoneOffset.UTC).toLocalDate()
        val csv = SettlementService.HEADER + "\n$day,PAYMENT,${tradeNo(order)},,CNY,50,0,50"
        val batch = settlement.importStatement(adminId(), "alipay", day, csv)
        val receipt = settlement.lines(batch, 0, false).single { it.orderNo == order.orderNo && it.kind == "PAYMENT" }
        assertEquals("CNY", receipt.localCurrency)
        if (hasPaidAt) {
            assertEquals(order.totalAmount, receipt.localGross)
            assertEquals("", receipt.difference)
        } else {
            assertNull(receipt.localGross)
            assertTrue("LOCAL_UNVERIFIED" in receipt.difference)
            assertTrue(settlement.lines(batch, 0, true).any { it.paymentRef == tradeNo(order) && it.difference == "CHANNEL_ONLY" })
        }
    }

    @Test
    fun `deferred refund notification remains scheduled for an already paid order`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val paid = notification(order)
        val closed = paid + mapOf("notify_id" to "${order.orderNo}-closed", "trade_status" to "TRADE_CLOSED")
        `when`(gateway.verifyNotification(paid)).thenReturn(true)
        `when`(gateway.verifyNotification(closed)).thenReturn(true)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))
        payments.reconcile(orderId)
        assertEquals(OrderStatus.PAID, orders.findStatusById(orderId))
        assertTrue(payments.acceptWebhook(closed))
        payments.reconcile(orderId)
        assertTrue(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
    }

    @Test
    fun `stale paid query does not drop refund recovery for a paid order`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val paid = notification(order)
        val refundNotice = paid + mapOf(
            "notify_id" to "${order.orderNo}-refund",
            "out_biz_no" to "merchant-refund",
            "trade_status" to "TRADE_CLOSED",
        )
        `when`(gateway.verifyNotification(paid)).thenReturn(true)
        `when`(gateway.verifyNotification(refundNotice)).thenReturn(true)
        assertTrue(payments.acceptWebhook(paid))
        assertTrue(payments.acceptWebhook(refundNotice))
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))

        payments.reconcile(orderId)

        assertEquals(OrderStatus.PAID, orders.findStatusById(orderId))
        assertTrue(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
    }

    @Test
    fun `repeated trade not found after expiry cannot release stock without verified gateway expiry`() {
        val order = order(expired = true).apply {
            alipayNotFoundObservedAt = LocalDateTime.ofInstant(START.minusSeconds(600), ZoneOffset.UTC)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(null)

        assertFalse(payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true))
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, current.status)
        assertTrue(current.paymentCancellationPending)
        assertEquals("ALIPAY_NOT_FOUND_REVIEW", payments.queryPayment(current, synchronize = false).failureCode)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `a signed closed status without payment or close evidence requires review`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED"))

        assertFalse(payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true))

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, current.status)
        assertEquals("ALIPAY_CLOSED_REVIEW", current.paymentReconcileError)
        assertEquals(tradeNo(order), current.alipayTradeNo)
        assertNull(current.alipayUnpaidCloseConfirmedAt)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `closed trade with payment evidence cannot use an earlier unpaid close marker to restock`() {
        val order = order(expired = true).apply {
            alipayUnpaidCloseConfirmedAt = LocalDateTime.ofInstant(START.minusSeconds(60), ZoneOffset.UTC)
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED").copy(fundsReported = true))

        assertFalse(payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true))

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, current.paymentStatus)
        assertEquals("ALIPAY_CLOSED_PAID_REVIEW", current.paymentReconcileError)
        assertNotNull(current.alipayRefundObservedAt)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `an unverifiable query cannot advance no trade evidence or release inventory`() {
        val order = order(expired = true).apply {
            alipayNotFoundObservedAt = LocalDateTime.ofInstant(START.minusSeconds(600), ZoneOffset.UTC)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenThrow(AlipayGatewayException("Unverified response"))

        assertFailsWith<AlipayGatewayException> { payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true) }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, current.status)
        assertEquals("ALIPAY_QUERY_UNVERIFIED", payments.queryPayment(current, synchronize = true).failureCode)
        assertNull(current.alipayNotFoundObservedAt)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `failed administrator synchronization invalidates prior no trade evidence`() {
        val order = order(expired = true).apply {
            alipayNotFoundObservedAt = LocalDateTime.ofInstant(START.minusSeconds(600), ZoneOffset.UTC)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        `when`(gateway.query(order.orderNo)).thenThrow(AlipayGatewayException("Unverified response"))

        assertEquals("ALIPAY_QUERY_UNVERIFIED", payments.queryPayment(order, synchronize = false).failureCode)
        assertNotNull(orders.findById(orderId).orElseThrow().alipayNotFoundObservedAt)
        assertEquals("ALIPAY_QUERY_UNVERIFIED", payments.queryPayment(order, synchronize = true).failureCode)

        val current = orders.findById(orderId).orElseThrow()
        assertNull(current.alipayNotFoundObservedAt)
        assertEquals("ALIPAY_QUERY_UNVERIFIED", current.paymentReconcileError)
    }

    @Test
    fun `paid notification invalidates concurrent close proof before it can release inventory`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val webhook = notification(order)
        val closeStarted = CountDownLatch(1)
        val closeMayReturn = CountDownLatch(1)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "WAIT_BUYER_PAY"))
        `when`(gateway.verifyNotification(webhook)).thenReturn(true)
        `when`(gateway.close(order.orderNo, tradeNo(order))).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            closeStarted.countDown()
            assertTrue(closeMayReturn.await(10, TimeUnit.SECONDS))
            true
        }

        Executors.newSingleThreadExecutor().use { executor ->
            val cancellation = executor.submit<Boolean> { payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true) }
            try {
                assertTrue(closeStarted.await(10, TimeUnit.SECONDS))
                assertTrue(payments.acceptWebhook(webhook))
            } finally {
                closeMayReturn.countDown()
            }
            assertFalse(cancellation.get(10, TimeUnit.SECONDS))
        }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PAID, current.status)
        assertNull(current.alipayUnpaidCloseConfirmedAt)
        val variant = variants.findById(variantId).orElseThrow()
        assertEquals(5, variant.warehouseVolume)
        assertEquals(1L, variant.salesVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").isEmpty())
    }

    @Test
    fun `verified close settles the same trade even if a concurrent query observed it closed first`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val closeStarted = CountDownLatch(1)
        val closeMayReturn = CountDownLatch(1)
        `when`(gateway.query(order.orderNo))
            .thenReturn(trade(order, "WAIT_BUYER_PAY"), trade(order, "TRADE_CLOSED"))
        `when`(gateway.close(order.orderNo, tradeNo(order))).thenAnswer {
            closeStarted.countDown()
            assertTrue(closeMayReturn.await(10, TimeUnit.SECONDS))
            true
        }

        Executors.newSingleThreadExecutor().use { executor ->
            val cancellation = executor.submit<Boolean> { payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true) }
            try {
                assertTrue(closeStarted.await(10, TimeUnit.SECONDS))
                val info = payments.queryPayment(orders.findById(orderId).orElseThrow(), synchronize = true)
                assertEquals("ALIPAY_CLOSED_REVIEW", info.failureCode)
                assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
            } finally {
                closeMayReturn.countDown()
            }
            assertTrue(cancellation.get(10, TimeUnit.SECONDS))
        }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, current.status)
        assertNotNull(current.alipayUnpaidCloseConfirmedAt)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").size)
    }

    @Test
    fun `successful unpaid close restores stock and a late payment queues compensation without collecting`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "WAIT_BUYER_PAY"))
        `when`(gateway.close(order.orderNo, tradeNo(order))).thenReturn(true)
        assertTrue(payments.cancelUnpaid(orderId, "CHANGE_CURRENCY", timeout = false))
        assertTrue(payments.cancelUnpaid(orderId, "CHANGE_CURRENCY", timeout = false))
        val webhook = notification(order)
        `when`(gateway.verifyNotification(webhook)).thenReturn(true)
        assertTrue(payments.acceptWebhook(webhook))
        assertTrue(payments.acceptWebhook(webhook))
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, current.status)
        assertEquals(OrderPaymentStatus.REFUNDING, current.paymentStatus)
        assertNotNull(current.refundAttemptKey)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAYMENT_CONFLICT_REFUND").size)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").isEmpty())

        val attempt = requireNotNull(current.refundAttemptKey)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenReturn(null, AlipayRefundQuery.Confirmed(order.totalAmount))
        payments.reconcileRefund(orderId, attempt)
        payments.reconcileRefund(orderId, attempt)
        val refunded = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, refunded.status)
        assertEquals(OrderPaymentStatus.REFUNDED, refunded.paymentStatus)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUND_CONFIRMED").size)
        verify(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @ParameterizedTest
    @ValueSource(strings = ["verified", "legacy", "network", "processing", "success", "unknown", "currency", "amount", "funds", "closed", "association", "race"])
    fun `only verified rejected refund may release its original shipment funding hold`(outcome: String) {
        val admin = adminId()
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundPreviousPaymentStatus = OrderPaymentStatus.PAID
            refundRequestedAt = LocalDateTime.ofInstant(START.minusSeconds(30), ZoneOffset.UTC)
            paidAt = START.minusSeconds(120)
            refundAttemptKey = "restore-rejection-$id"
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val orderId = order.id!!
        val attempt = order.refundAttemptKey!!
        val tradeNo = order.alipayTradeNo!!
        val variant = stockFor(order)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo)).thenReturn(null)
        doThrow(AlipayRefundRejectedException("ACQ.TRADE_NOT_ALLOW_REFUND"))
            .`when`(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo)
        payments.reconcileRefund(orderId, attempt)
        val task = paymentTasks.list(admin, 0, 20, null, orderId).content.single()
        val taskId = task.id!!
        assertEquals(PaymentTaskScope.ALIPAY_REFUND_REJECTED, task.eventType)
        assertEquals("ACQ.TRADE_NOT_ALLOW_REFUND", PaymentTaskScope.alipayRejection(task)?.channelCode)
        assertTrue(orders.findById(orderId).orElseThrow().hasAlipayShipmentFundingHold())
        assertFailsWith<top.foxball.shopmall.handler.BusinessException> { paymentTasks.retry(admin, taskId, "禁止重提原单") }

        if (outcome == "legacy") {
            task.status = OutboxEvent.Status.ACKNOWLEDGED
            task.lastErrorCode = null
            task.acknowledgedAt = START.minusSeconds(300)
            outbox.saveAndFlush(task)
            assertEquals(taskId, paymentTasks.list(admin, 0, 20, OutboxEvent.Status.NEEDS_REPLAY, orderId).content.single().id)
            assertTrue(paymentTasks.list(admin, 0, 20, OutboxEvent.Status.ACKNOWLEDGED, orderId).isEmpty)
        }
        if (outcome == "association") transactions.executeWithoutResult {
            requireNotNull(orders.lockById(orderId)).alipayObservedRefundNo = "independent-refund"
        }
        val validTrade = trade(order, "TRADE_SUCCESS").copy(receiptAmount = order.totalAmount)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo, requireExistingTrade = true)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            when (outcome) {
                "network" -> throw AlipayGatewayException("fixture failed query")
                "processing" -> AlipayRefundQuery.Processing
                "success" -> AlipayRefundQuery.Confirmed(order.totalAmount)
                "unknown" -> AlipayRefundQuery.Unconfirmed
                else -> null
            }
        }
        `when`(gateway.query(order.orderNo)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            when (outcome) {
                "currency" -> validTrade.copy(currency = "USD")
                "amount" -> validTrade.copy(receiptAmount = BigDecimal.ONE)
                "funds" -> validTrade.copy(additionalStatus = "SELLER_NOT_RECEIVED")
                "closed" -> validTrade.copy(status = "TRADE_CLOSED")
                "race" -> {
                    transactions.executeWithoutResult {
                        requireNotNull(orders.lockById(orderId)).paymentRevision += 1
                    }
                    validTrade
                }
                else -> validTrade
            }
        }
        val reason = "已核对原交易及退款编号"
        if (outcome in setOf("verified", "legacy")) {
            repeat(2) {
                val restored = payments.restoreFulfillmentAfterRefundRejection(admin, taskId, reason)
                assertEquals(OutboxEvent.Status.ACKNOWLEDGED, restored.status)
                assertEquals(admin, restored.lastReplayedBy)
                assertNotNull(restored.lastReplayedAt)
            }
            val updated = orders.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.PAID, updated.status)
            assertEquals(OrderPaymentStatus.PAID, updated.paymentStatus)
            assertFalse(updated.hasAlipayShipmentFundingHold())
            assertEquals(attempt, updated.refundAttemptKey)
            assertEquals("FAILED", payments.queryRefund(updated).providerRefundStatus)
            val audit = audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 10)).content.single()
            assertEquals(admin, audit.operatorId)
            assertEquals(reason, audit.reason)
            assertEquals(reason, PaymentTaskScope.alipayRejection(outbox.findById(taskId).orElseThrow())?.resolutionReason)
        } else {
            if (outcome == "network") {
                assertFailsWith<AlipayGatewayException> { payments.restoreFulfillmentAfterRefundRejection(admin, taskId, reason) }
            } else {
                assertFailsWith<OrderStatusException> { payments.restoreFulfillmentAfterRefundRejection(admin, taskId, reason) }
            }
            assertTrue(orders.findById(orderId).orElseThrow().hasAlipayShipmentFundingHold())
            assertEquals(OrderPaymentStatus.REFUND_FAILED, orders.findById(orderId).orElseThrow().paymentStatus)
            assertTrue(audits.findByTaskIdOrderByReplayedAtDescIdDesc(taskId, PageRequest.of(0, 10)).isEmpty)
        }
        assertEquals(5, variants.findById(variant).orElseThrow().warehouseVolume)
        assertEquals(0L, variants.findById(variant).orElseThrow().salesVolume)
        verify(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo)
    }

    @Test
    fun `operator can close a channel verified unpaid closed trade and retain the evidence once`() {
        val adminId = adminId()
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED"))
        assertFalse(payments.cancelUnpaid(orderId, "PAYMENT_TIMEOUT", timeout = true))

        val cancelled = payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, CLOSED_EVIDENCE)
        assertFailsWith<OrderStatusException> {
            payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, CLOSED_EVIDENCE)
        }

        assertEquals(OrderStatus.CANCELLED, cancelled.status)
        assertEquals(OrderPaymentStatus.CANCELLED, cancelled.paymentStatus)
        assertEquals(tradeNo(order), cancelled.alipayTradeNo)
        assertNull(cancelled.alipayUnpaidCloseConfirmedAt)
        assertEquals("ALIPAY_CHANNEL_VERIFIED_UNPAID", cancelled.cancelReason)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
        val cancellations = outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED")
        val audit = JsonMapper().readTree(cancellations.single().payload)
        assertEquals(adminId, audit.path("adminId").asLong())
        assertEquals("CLOSED_UNPAID", audit.path("alipayChannelResult").asString())
        assertEquals(CLOSED_EVIDENCE, audit.path("alipayVerificationReason").asString())
    }

    @Test
    fun `operator closure requires current administrator role after the channel query`() {
        val adminId = adminId()
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            transactions.executeWithoutResult { requireNotNull(users.findByIdForUpdate(adminId)).role = Role.CUSTOMER }
            trade(order, "TRADE_CLOSED")
        }

        assertFailsWith<ForbiddenException> {
            payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, CLOSED_EVIDENCE)
        }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PENDING_PAYMENT, current.status)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, current.paymentStatus)
        assertEquals(order.paymentRevision, current.paymentRevision)
        assertNull(current.alipayClosedObservedAt)
        assertNull(current.cancelledAt)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        for (eventType in listOf("CANCELLED", "TIMEOUT")) {
            assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, eventType).isEmpty())
        }
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType(
            OrderStockMovement.AGGREGATE_TYPE, variantId, OrderStockMovement.EVENT_TYPE,
        ).isEmpty())
    }

    @Test
    fun `operator verified absence remains scheduled and recovers a payment without a notification`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(null, trade(order, "TRADE_SUCCESS"))
        payments.confirmExpiredUnpaid(adminId(), order.orderNo, UnpaidChannelResult.TRADE_NOT_EXIST, ABSENCE_EVIDENCE)
        assertTrue(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))

        payments.reconcile(orderId)
        val attempt = requireNotNull(orders.findById(orderId).orElseThrow().refundAttemptKey)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenReturn(null, AlipayRefundQuery.Confirmed(order.totalAmount))
        payments.reconcileRefund(orderId, attempt)
        payments.reconcileRefund(orderId, attempt)

        val refunded = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, refunded.status)
        assertEquals(OrderPaymentStatus.REFUNDED, refunded.paymentStatus)
        assertFalse(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
        val variant = variants.findById(variantId).orElseThrow()
        assertEquals(6, variant.warehouseVolume)
        assertEquals(0L, variant.salesVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "PAID").isEmpty())
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUND_CONFIRMED").size)
        verify(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @Test
    fun `late payment watch stops after the bounded interval and admin reconciliation still compensates`() {
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        `when`(gateway.query(order.orderNo)).thenReturn(null)
        payments.confirmExpiredUnpaid(adminId(), order.orderNo, UnpaidChannelResult.TRADE_NOT_EXIST, ABSENCE_EVIDENCE)
        transactions.executeWithoutResult {
            val current = requireNotNull(orders.lockById(orderId))
            val cancelledAt = START.minus(Duration.ofDays(8))
            current.cancelledAt = cancelledAt
            current.alipayNoticePendingAt = LocalDateTime.ofInstant(cancelledAt, ZoneOffset.UTC)
        }

        payments.reconcile(orderId)
        verify(gateway, times(1)).query(order.orderNo)
        assertFalse(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))
        val info = payments.queryPayment(orders.findById(orderId).orElseThrow(), synchronize = true)

        assertEquals(OrderStatus.CANCELLED, info.orderStatus)
        assertEquals(OrderPaymentStatus.REFUNDING, info.paymentStatus)
        assertEquals(6, variants.findById(variantId).orElseThrow().warehouseVolume)
    }

    @Test
    fun `operator closure rejects existing payment evidence mismatches and unverifiable results`() {
        val adminId = adminId()
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val closed = trade(order, "TRADE_CLOSED")
        `when`(gateway.query(order.orderNo))
            .thenReturn(closed.copy(fundsReported = true), closed.copy(tradeNo = "wrong"), trade(order, "TRADE_SUCCESS"))
            .thenThrow(AlipayGatewayException("Unverified response"))

        assertFailsWith<ParamErrorException> {
            payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, "  ")
        }
        repeat(4) {
            assertFailsWith<OrderStatusException> {
                payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, CLOSED_EVIDENCE)
            }
        }
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.findStatusById(orderId))
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").isEmpty())
    }

    @Test
    fun `operator confirmation retains closed trade funds evidence across a later incomplete query`() {
        val adminId = adminId()
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val closed = trade(order, "TRADE_CLOSED")
        `when`(gateway.query(order.orderNo)).thenReturn(closed.copy(fundsReported = true), closed, null)

        repeat(2) {
            assertFailsWith<OrderStatusException> {
                payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.CLOSED_UNPAID, CLOSED_EVIDENCE)
            }
        }

        val current = orders.findById(orderId).orElseThrow()
        assertNotNull(current.alipayRefundObservedAt)
        assertEquals("ALIPAY_CLOSED_PAID_REVIEW", current.paymentReconcileError)
        assertEquals("ALIPAY_CLOSED_PAID_REVIEW", payments.queryPayment(current, synchronize = false).failureCode)
        assertEquals(OrderPaymentStatus.PENDING_PAYMENT, current.paymentStatus)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").isEmpty())
    }

    @Test
    fun `operator closure locks again and rejects a payment notice received during the channel query`() {
        val adminId = adminId()
        val order = order(expired = true)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val webhook = notification(order)
        val queryStarted = CountDownLatch(1)
        val queryMayReturn = CountDownLatch(1)
        `when`(gateway.verifyNotification(webhook)).thenReturn(true)
        `when`(gateway.query(order.orderNo)).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            queryStarted.countDown()
            assertTrue(queryMayReturn.await(10, TimeUnit.SECONDS))
            null
        }

        Executors.newSingleThreadExecutor().use { executor ->
            val confirmation = executor.submit<OrderStatusException> {
                assertFailsWith<OrderStatusException> {
                    payments.confirmExpiredUnpaid(adminId, order.orderNo, UnpaidChannelResult.TRADE_NOT_EXIST, ABSENCE_EVIDENCE)
                }
            }
            try {
                assertTrue(queryStarted.await(10, TimeUnit.SECONDS))
                assertTrue(payments.acceptWebhook(webhook))
            } finally {
                queryMayReturn.countDown()
            }
            assertTrue(confirmation.get(10, TimeUnit.SECONDS).message.orEmpty().contains("核验期间"))
        }

        val current = orders.findById(orderId).orElseThrow()
        val variant = variants.findById(variantId).orElseThrow()
        assertEquals(OrderStatus.PAID, current.status)
        assertEquals(5, variant.warehouseVolume)
        assertEquals(1L, variant.salesVolume)
        assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "CANCELLED").isEmpty())
    }

    @Test
    fun `deleted fulfilled refund reverses sales once without restocking across queries and notifications`() {
        for (previous in listOf(OrderStatus.DELIVERED, OrderStatus.COMPLETED)) {
            val order = order().apply {
                status = OrderStatus.DELETED
                deletedPreviousStatus = previous
                paymentStatus = OrderPaymentStatus.REFUNDING
                refundPreviousStatus = OrderStatus.DELETED
                refundAttemptKey = "deleted-fulfilled-$id"
                alipayTradeNo = tradeNo(this)
                paidAt = START.minusSeconds(300)
                refundedAmount = BigDecimal("10.00")
            }.let(orders::saveAndFlush)
            val orderId = requireNotNull(order.id)
            val variantId = stockFor(order)
            transactions.executeWithoutResult { variants.findById(variantId).orElseThrow().salesVolume = 3 }
            val attempt = requireNotNull(order.refundAttemptKey)
            `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order))).thenAnswer {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                AlipayRefundQuery.Confirmed(BigDecimal("40.00"))
            }

            repeat(2) { payments.reconcileRefund(orderId, attempt, submit = false) }
            payments.queryRefund(orders.findById(orderId).orElseThrow())
            val duplicateNotice = notification(order) + mapOf(
                "notify_id" to "deleted-refund-$orderId",
                "trade_status" to "TRADE_CLOSED",
                "out_biz_no" to attempt,
                "gmt_refund" to "2026-11-22 12:00:00",
            )
            `when`(gateway.verifyNotification(duplicateNotice)).thenReturn(true)
            repeat(2) { assertTrue(payments.acceptWebhook(duplicateNotice)) }
            `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED"))
            payments.queryPayment(orders.findById(orderId).orElseThrow(), synchronize = true)

            val current = orders.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.DELETED, current.status)
            assertEquals(previous, current.deletedPreviousStatus)
            assertEquals(OrderPaymentStatus.REFUNDED, current.paymentStatus)
            assertEquals(order.totalAmount, current.refundedAmount)
            assertTrue(current.refundInventoryApplied)
            assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
            assertEquals(2L, variants.findById(variantId).orElseThrow().salesVolume)
            assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUNDED").size)
        }
    }

    @Test
    fun `deleted cancelled and already refunded alipay orders never account inventory again`() {
        for (previous in listOf(OrderStatus.CANCELLED, OrderStatus.REFUNDED)) {
            val order = order().apply {
                status = OrderStatus.DELETED
                deletedPreviousStatus = previous
                paymentStatus = OrderPaymentStatus.REFUNDING
                refundPreviousStatus = OrderStatus.DELETED
                refundAttemptKey = "deleted-settled-$id"
                alipayTradeNo = tradeNo(this)
                paidAt = START.minusSeconds(300)
            }.let(orders::saveAndFlush)
            val orderId = requireNotNull(order.id)
            val variantId = stockFor(order)
            transactions.executeWithoutResult { variants.findById(variantId).orElseThrow().salesVolume = 3 }
            val attempt = requireNotNull(order.refundAttemptKey)
            `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
                .thenReturn(AlipayRefundQuery.Confirmed(order.totalAmount))

            repeat(2) { payments.reconcileRefund(orderId, attempt, submit = false) }

            val current = orders.findById(orderId).orElseThrow()
            assertEquals(OrderStatus.DELETED, current.status)
            assertEquals(previous, current.deletedPreviousStatus)
            assertEquals(OrderPaymentStatus.REFUNDED, current.paymentStatus)
            assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
            assertEquals(3L, variants.findById(variantId).orElseThrow().salesVolume)
            assertTrue(outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUNDED").isEmpty())
        }
    }

    @Test
    fun `conclusive refund rejection restores the order and recovery confirms with the original attempt`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundAttemptKey = "refund-rejected-$id"
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val attempt = requireNotNull(order.refundAttemptKey)
        val variantId = stockFor(order)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order))).thenReturn(null)

        doThrow(AlipayRefundRejectedException("ACQ.TRADE_HAS_FINISHED"))
            .`when`(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
        payments.reconcileRefund(orderId, attempt)

        val rejected = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.PAID, rejected.status)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, rejected.paymentStatus)
        assertEquals(attempt, rejected.refundAttemptKey)
        assertEquals("ALIPAY_REFUND_WINDOW_CLOSED", rejected.paymentReconcileError)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertFalse(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))

        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenReturn(AlipayRefundQuery.Confirmed(order.totalAmount))
        payments.reconcileRefund(orderId, attempt, submit = false)

        val confirmed = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.REFUNDED, confirmed.status)
        assertEquals(OrderPaymentStatus.REFUNDED, confirmed.paymentStatus)
        assertEquals(order.totalAmount, confirmed.refundedAmount)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUND_CONFIRMED").size)
        val task = outbox.findFirstByAggregateTypeAndAggregateIdAndEventTypeOrderByIdDesc(
            "ORDER", orderId, PaymentTaskScope.ALIPAY_REFUND_REJECTED,
        )!!
        assertEquals(OutboxEvent.Status.ACKNOWLEDGED, task.status)
        assertEquals(PaymentTaskScope.ALIPAY_REFUND_LATER_CONFIRMED, task.lastErrorCode)
        verify(gateway).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @Test
    fun `unverified refund query never submits and retains recovery error`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundAttemptKey = "refund-unknown-$id"
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val attempt = requireNotNull(order.refundAttemptKey)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenThrow(AlipayGatewayException("unverifiable"))

        assertFailsWith<AlipayGatewayException> { payments.reconcileRefund(orderId, attempt) }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDING, current.paymentStatus)
        assertEquals(attempt, current.refundAttemptKey)
        assertEquals("ALIPAY_REFUND_UNVERIFIED", current.paymentReconcileError)
        verify(gateway, never()).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @Test
    fun `lost refund response with a prior partial amount recovers from the same attempt`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundAttemptKey = "remaining-refund-$id"
            alipayTradeNo = tradeNo(this)
            refundedAmount = BigDecimal("10.00")
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val attempt = requireNotNull(order.refundAttemptKey)
        val remaining = BigDecimal("40.00")
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenReturn(null, AlipayRefundQuery.Unconfirmed, AlipayRefundQuery.Processing, AlipayRefundQuery.Confirmed(remaining))
        doThrow(AlipayGatewayException("timed out after submission"))
            .`when`(gateway).refund(order.orderNo, attempt, remaining, tradeNo(order))

        assertFailsWith<AlipayGatewayException> { payments.reconcileRefund(orderId) }
        payments.reconcileRefund(orderId)
        val pending = orders.findById(orderId).orElseThrow()
        assertEquals(attempt, pending.refundAttemptKey)
        assertEquals("ALIPAY_REFUND_UNVERIFIED", pending.paymentReconcileError)
        val view = payments.queryRefund(pending)
        assertEquals("PENDING", view.providerRefundStatus)
        assertEquals(BigDecimal("10.00"), view.refundedAmount)
        assertNull(view.refundAmount)
        assertTrue(view.refunds.isEmpty())

        payments.reconcileRefund(orderId)
        val confirmed = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDED, confirmed.paymentStatus)
        assertEquals(attempt, confirmed.refundAttemptKey)
        assertEquals(order.totalAmount, confirmed.refundedAmount)
        val confirmation = outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "REFUND_CONFIRMED").single()
        assertEquals(remaining, top.foxball.shopmall.service.PaymentRefundNoticeCodec.decode(confirmation.payload).refund.amount.value)
        verify(gateway).refund(order.orderNo, attempt, remaining, tradeNo(order))
    }

    @Test
    fun `refund notice received during absence query prevents channel submission and keeps the original attempt`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundAttemptKey = "local-attempt-$id"
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val attempt = requireNotNull(order.refundAttemptKey)
        val external = notification(order) + mapOf(
            "notify_id" to "concurrent-external-$orderId",
            "out_biz_no" to "external-refund",
            "refund_fee" to "10.00",
        )
        val local = external + mapOf("notify_id" to "concurrent-local-$orderId", "out_biz_no" to attempt)
        `when`(gateway.verifyNotification(external)).thenReturn(true)
        `when`(gateway.verifyNotification(local)).thenReturn(true)
        val queryStarted = CountDownLatch(1)
        val noticesApplied = CountDownLatch(1)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order))).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            queryStarted.countDown()
            assertTrue(noticesApplied.await(10, TimeUnit.SECONDS))
            null
        }
        Executors.newSingleThreadExecutor().use { executor ->
            val reconcile = executor.submit { payments.reconcileRefund(orderId) }
            try {
                assertTrue(queryStarted.await(10, TimeUnit.SECONDS))
                assertTrue(payments.acceptWebhook(external))
                assertTrue(payments.acceptWebhook(local))
            } finally {
                noticesApplied.countDown()
            }
            reconcile.get(10, TimeUnit.SECONDS)
        }
        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDING, current.paymentStatus)
        assertEquals(attempt, current.refundAttemptKey)
        assertEquals("external-refund", current.alipayObservedRefundNo)
        assertTrue(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
        verify(gateway, never()).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @Test
    fun `late finished payment records an expired compensation without reopening the cancelled order`() {
        val order = order().apply {
            status = OrderStatus.CANCELLED
            paymentStatus = OrderPaymentStatus.CANCELLED
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val late = notification(order) + ("trade_status" to "TRADE_FINISHED")
        `when`(gateway.verifyNotification(late)).thenReturn(true)

        repeat(2) { assertTrue(payments.acceptWebhook(late)) }

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderStatus.CANCELLED, current.status)
        assertEquals(OrderPaymentStatus.REFUND_FAILED, current.paymentStatus)
        assertEquals("${order.orderNo}-cancel", current.refundAttemptKey)
        assertEquals("ALIPAY_REFUND_WINDOW_CLOSED", current.paymentReconcileError)
        assertNotNull(current.paidAt)
        assertFalse(orders.findPaymentRecoveryIds(0, PageRequest.of(0, 100)).contains(orderId))
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(1, outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", orderId, "ALIPAY_REFUND_REJECTED").size)
        verify(gateway, never()).refund(order.orderNo, requireNotNull(current.refundAttemptKey), order.totalAmount, tradeNo(order))
    }

    @Test
    fun `unverified external refund evidence pauses channel submission but can confirm the bound refund`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundPreviousStatus = OrderStatus.PAID
            refundAttemptKey = "bound-attempt-$id"
            alipayTradeNo = tradeNo(this)
            alipayRefundObservedAt = LocalDateTime.ofInstant(START, ZoneOffset.UTC)
            alipayObservedRefundNo = "external-refund"
        }.let(orders::saveAndFlush)
        val orderId = requireNotNull(order.id)
        val attempt = requireNotNull(order.refundAttemptKey)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order))).thenReturn(null)

        payments.reconcileRefund(orderId, attempt)

        val current = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDING, current.paymentStatus)
        assertEquals(attempt, current.refundAttemptKey)
        assertEquals("ALIPAY_REFUND_REVIEW", current.paymentReconcileError)
        `when`(gateway.queryRefund(order.orderNo, attempt, tradeNo(order)))
            .thenReturn(AlipayRefundQuery.Confirmed(order.totalAmount))
        payments.reconcileRefund(orderId, attempt)
        assertEquals(OrderPaymentStatus.REFUNDED, orders.findById(orderId).orElseThrow().paymentStatus)
        verify(gateway, never()).refund(order.orderNo, attempt, order.totalAmount, tradeNo(order))
    }

    @Test
    fun `separate external refund notices reconcile once across concurrent queries and preserve shipped stock`() {
        val order = order()
        val orderId = requireNotNull(order.id)
        val variantId = stockFor(order)
        val paid = notification(order)
        `when`(gateway.verifyNotification(anyMap())).thenReturn(true)
        assertTrue(payments.acceptWebhook(paid))
        transactions.executeWithoutResult {
            orders.lockById(orderId)!!.apply { status = OrderStatus.SHIPPED }
        }
        val first = paid + mapOf("notify_id" to "n1-$orderId", "out_biz_no" to "r1", "refund_fee" to "49.99")
        val second = first + mapOf("notify_id" to "n2-$orderId", "out_biz_no" to "r2")
        assertTrue(payments.acceptWebhook(first))
        assertTrue(payments.acceptWebhook(second))
        assertTrue(payments.acceptWebhook(first))
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))
        `when`(gateway.queryRefund(order.orderNo, "r1", tradeNo(order))).thenReturn(AlipayRefundQuery.Confirmed(BigDecimal("12.34")))
        `when`(gateway.queryRefund(order.orderNo, "r2", tradeNo(order))).thenReturn(AlipayRefundQuery.Processing)
        payments.queryPayment(orders.findById(orderId).orElseThrow(), true)
        val partial = orders.findById(orderId).orElseThrow()
        assertEquals(BigDecimal("12.34"), partial.refundedAmount)
        assertEquals(OrderStatus.SHIPPED, partial.status)
        assertEquals(OrderPaymentStatus.PARTIALLY_REFUNDED, partial.paymentStatus)
        assertFalse(partial.refundInventoryApplied)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(1L, variants.findById(variantId).orElseThrow().salesVolume)
        val ready = CountDownLatch(2)
        `when`(gateway.queryRefund(order.orderNo, "r2", tradeNo(order))).thenAnswer {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            ready.countDown()
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            AlipayRefundQuery.Confirmed(BigDecimal("37.66"))
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val futures = (1..2).map { pool.submit { payments.queryPayment(partial, true) } }
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        }
        assertTrue(payments.acceptWebhook(second + ("notify_id" to "new-notify-$orderId")))
        val final = orders.findById(orderId).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDED, final.paymentStatus)
        assertEquals(order.totalAmount, final.refundedAmount)
        assertEquals(5, variants.findById(variantId).orElseThrow().warehouseVolume)
        assertEquals(0L, variants.findById(variantId).orElseThrow().salesVolume)
        assertEquals(2, outbox.findRefundConfirmationPayloads(orderId).size)
        assertEquals(setOf("r1", "r2"), payments.queryRefund(final).refunds.map { it.providerRefundId }.toSet())
    }

    @Test
    fun `legacy observed refund is recoverable and an unattributed prior balance stays in review`() {
        val order = order().apply {
            alipayTradeNo = tradeNo(this)
            alipayObservedRefundNo = "legacy"
            alipayRefundObservedAt = LocalDateTime.ofInstant(START, ZoneOffset.UTC)
            status = OrderStatus.PAID
            paymentStatus = OrderPaymentStatus.PAID
        }.let(orders::saveAndFlush)
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_SUCCESS"))
        `when`(gateway.queryRefund(order.orderNo, "legacy", tradeNo(order))).thenReturn(AlipayRefundQuery.Confirmed(BigDecimal("10.00")))
        payments.queryPayment(order, true)
        val partial = orders.findById(order.id!!).orElseThrow()
        assertEquals(BigDecimal("10.00"), partial.refundedAmount)
        partial.refundedAmount = BigDecimal("20.00")
        partial.alipayObservedRefundNo = "unattributed"
        partial.alipayRefundObservedAt = LocalDateTime.ofInstant(START, ZoneOffset.UTC)
        orders.saveAndFlush(partial)
        `when`(gateway.queryRefund(order.orderNo, "unattributed", tradeNo(order))).thenReturn(AlipayRefundQuery.Confirmed(BigDecimal("10.00")))
        payments.queryPayment(partial, true)
        val review = orders.findById(order.id!!).orElseThrow()
        assertEquals(BigDecimal("20.00"), review.refundedAmount)
        assertEquals("ALIPAY_REFUND_REVIEW", review.paymentReconcileError)
        assertEquals(1, outbox.findRefundConfirmationPayloads(order.id!!).size)
    }

    @Test
    fun `recovery allocates a simultaneous channel refund before comparing the local remaining request`() {
        val order = order().apply {
            status = OrderStatus.REFUNDING
            paymentStatus = OrderPaymentStatus.REFUNDING
            refundAttemptKey = "merchant-local"
            refundRequestedAt = LocalDateTime.ofInstant(START, ZoneOffset.UTC)
            refundPreviousStatus = OrderStatus.PAID
            alipayTradeNo = tradeNo(this)
        }.let(orders::saveAndFlush)
        val outside = notification(order) + mapOf("out_request_no" to "external-10", "refund_fee" to "50.00")
        `when`(gateway.verifyNotification(outside)).thenReturn(true)
        assertTrue(payments.acceptWebhook(outside))
        `when`(gateway.query(order.orderNo)).thenReturn(trade(order, "TRADE_CLOSED"))
        `when`(gateway.queryRefund(order.orderNo, "external-10", tradeNo(order))).thenReturn(AlipayRefundQuery.Confirmed(BigDecimal("10.00")))
        `when`(gateway.queryRefund(order.orderNo, "merchant-local", tradeNo(order))).thenReturn(AlipayRefundQuery.Confirmed(BigDecimal("40.00")))
        payments.reconcile(order.id!!)
        val current = orders.findById(order.id!!).orElseThrow()
        assertEquals(OrderPaymentStatus.REFUNDED, current.paymentStatus)
        assertEquals(order.totalAmount, current.refundedAmount)
        assertEquals(2, outbox.findRefundConfirmationPayloads(order.id!!).size)
    }

    private fun adminId(): Long {
        val name = "alipay-${UUID.randomUUID().toString().take(16)}"
        return requireNotNull(users.saveAndFlush(
            User(username = name, email = "$name@example.invalid", password = "fixture", role = Role.ADMIN),
        ).id)
    }

    private fun order(expired: Boolean = false): OrderEntity {
        val expiresAt = if (expired) START.minusSeconds(3600) else START.plusSeconds(600)
        return orders.saveAndFlush(
            OrderEntity(
                orderNo = "ALIPAY-${UUID.randomUUID().toString().take(18)}",
                customerId = 7001,
                totalAmount = BigDecimal("50.00"),
                itemsSubtotal = BigDecimal("50.00"),
                currency = "CNY",
                paymentProvider = "alipay",
                expiresAt = expiresAt,
                alipayStartedAt = LocalDateTime.ofInstant(expiresAt.minusSeconds(600), ZoneOffset.UTC),
                alipayExpiresAt = LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC),
                alipayAppId = APP_ID,
                alipaySellerId = SELLER_ID,
                shippingAddress = OrderShippingAddress(
                    name = "Payment Test",
                    phone = "+8610000000000",
                    country = "CN",
                    city = "Shanghai",
                    address1 = "Test address",
                ),
            ),
        )
    }

    private fun stockFor(order: OrderEntity): Long = requireNotNull(transactions.execute {
        val productType = ProductType(code = "ALI_${order.id}", name = "Payment test")
        entityManager.persist(productType)
        val product = Product(productType = productType, name = "Payment product")
        val variant = ProductVariant(
            sku = "ALI-${order.id}",
            color = "Black",
            price = BigDecimal("50.00"),
            warehouseVolume = 5,
            salesVolume = 0,
            status = ProductVariant.Status.ACTIVE,
            optionSignature = "color=black",
        ).also(product::addVariant)
        entityManager.persist(product)
        entityManager.flush()
        val variantId = requireNotNull(variant.id)
        items.saveAndFlush(
            OrderItem(
                order = order,
                productId = requireNotNull(product.id),
                variantId = variantId,
                sku = variant.sku,
                productSnapshot = "{}",
                unitPrice = BigDecimal("50.00"),
                quantity = 1,
                lineTotal = BigDecimal("50.00"),
            ),
        )
        variantId
    })

    private fun notification(order: OrderEntity) = mapOf(
        "app_id" to APP_ID,
        "seller_id" to SELLER_ID,
        "notify_id" to order.orderNo,
        "out_trade_no" to order.orderNo,
        "trade_no" to tradeNo(order),
        "trade_status" to "TRADE_SUCCESS",
        "total_amount" to order.totalAmount.toPlainString(),
        "receipt_currency_type" to "A",
        "sign_type" to "RSA2",
        "sign" to "verified-fixture",
    )

    private fun verifySignedForms(): (Map<String, String>) -> Map<String, String> {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoder = Base64.getEncoder()
        val privateKey = encoder.encodeToString(keyPair.private.encoded)
        val verifier = AlipayGateway(
            mock(AlipayClient::class.java), AlipayProperties(),
            encoder.encodeToString(keyPair.public.encoded), Clock.fixed(START, ZoneOffset.UTC),
        )
        `when`(gateway.verifyNotification(anyMap())).thenAnswer { verifier.verifyNotification(it.getArgument(0)) }
        return { fields ->
            fields + mapOf(
                "sign_type" to "RSA2",
                "sign" to AlipaySignature.sign(fields, privateKey, "UTF-8", "RSA2"),
            )
        }
    }

    private fun formWebhook(fields: Map<String, String>): String? {
        val body = fields.entries.joinToString("&") { (name, value) ->
            "${URLEncoder.encode(name, Charsets.UTF_8)}=${URLEncoder.encode(value, Charsets.UTF_8)}"
        }
        val request = MockHttpServletRequest().apply {
            setContent(body.toByteArray(Charsets.UTF_8))
            characterEncoding = "UTF-8"
            contentType = "application/x-www-form-urlencoded"
        }
        return AlipayWebhookController(payments).webhook(request).body
    }

    private fun trade(order: OrderEntity, status: String) = AlipayTrade(order.orderNo, tradeNo(order), status, order.totalAmount, null)

    private fun tradeNo(order: OrderEntity) = "2026112210000000000${order.id}"

    @TestConfiguration(proxyBeanMethods = false)
    class Configuration {
        @Bean
        fun clock(): Clock = Clock.fixed(START, ZoneOffset.UTC)

        @Bean
        fun alipayProperties() = AlipayProperties().apply {
            enabled = true
            appId = APP_ID
            sellerId = SELLER_ID
        }
    }

    private companion object {
        val START: Instant = Instant.parse("2026-11-22T04:00:00Z")
        const val APP_ID = "2026112200000001"
        const val SELLER_ID = "2088000000000001"
        const val CLOSED_EVIDENCE = "从商家平台查到该交易关闭，按订单号核对资金流水确认从未收款"
        const val ABSENCE_EVIDENCE = "按商户订单号核对交易和账单确认无收款，已复核旧收银台链接失效"
    }
}
