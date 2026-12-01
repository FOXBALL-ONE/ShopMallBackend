package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import top.foxball.shopmall.authentication.LoginTokenAuthentication
import top.foxball.shopmall.entity.jdbc.CartItem
import top.foxball.shopmall.entity.jdbc.CustomerReview
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderItem
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ShoppingCart
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.entity.jdbc.StoredFile
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketMessage
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageAttachment
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageSender
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.UserStatusException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.repository.StoredFileRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.AdminProductServiceImpl
import top.foxball.shopmall.service.impl.CustomerReviewServiceImpl
import top.foxball.shopmall.service.impl.ProductVariantServiceImpl
import top.foxball.shopmall.service.impl.UserServiceImpl
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 使用真实 JPA 仓储和服务事务验证历史引用保护，文件删除和会话撤销作为外部副作用替身。 */
@DataJpaTest
@ActiveProfiles("test")
@Import(
    UserServiceImpl::class,
    CustomerReviewServiceImpl::class,
    SupportRoleAuthorizationStore::class,
    AdminAccessService::class,
    AdminProductServiceImpl::class,
    ProductVariantServiceImpl::class,
    AttributeValidationService::class,
    OptionSignatureService::class,
)
class HistoricalOrderDeletionProtectionIntegrationTest @Autowired constructor(
    private val userService: UserService,
    private val productService: AdminProductService,
    private val variantService: ProductVariantService,
    private val userRepository: UserRepository,
    private val orderRepository: OrderRepository,
    private val itemRepository: OrderItemRepository,
    private val productRepository: ProductRepository,
    private val variantRepository: ProductVariantRepository,
    private val cartRepository: ShoppingCartRepository,
    private val storedFileRepository: StoredFileRepository,
    private val entityManager: EntityManager,
) {
    @MockitoBean
    private lateinit var fileService: FileService

    @MockitoBean
    private lateinit var loginTokenAuthentication: LoginTokenAuthentication

    @MockitoBean
    private lateinit var passwordEncoder: PasswordEncoder

    @ParameterizedTest
    @EnumSource(OrderPaymentStatus::class)
    fun `every payment state protects user order items and related records from purge`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val user = createUser("payment")
        val product = createProduct("PAYMENT")
        val variant = product.variants.first()
        val order = createOrder(user, "PAYMENT", paymentStatus = paymentStatus)
        val item = createOrderItem(order, variant)
        val cart = createCart(user, variant)
        val message = createSupportMessage(user)
        val userId = requireNotNull(user.id)
        entityManager.flush()
        entityManager.clear()

        val error = assertFailsWith<UserStatusException> { userService.purgeUserById(userId) }

        assertTrue(error.message.orEmpty().contains("历史订单"))
        entityManager.flush()
        entityManager.clear()
        assertEquals(Status.DELETED, userRepository.findById(userId).orElseThrow().status)
        assertEquals(paymentStatus, orderRepository.findById(requireNotNull(order.id)).orElseThrow().paymentStatus)
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
        assertTrue(cartRepository.existsById(requireNotNull(cart.id)))
        assertNotNull(entityManager.find(SupportTicket::class.java, requireNotNull(message.ticket?.id)))
        assertNotNull(entityManager.find(SupportTicketMessage::class.java, requireNotNull(message.id)))
        verifyNoInteractions(fileService, loginTokenAuthentication)
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class)
    fun `all historical order statuses block user purge even without order items`(status: OrderStatus) {
        val user = createUser("status")
        val order = createOrder(user, "STATUS", status = status)
        entityManager.clear()

        assertFailsWith<UserStatusException> { userService.purgeUserById(requireNotNull(user.id)) }

        assertTrue(userRepository.existsById(requireNotNull(user.id)))
        assertEquals(status, orderRepository.findById(requireNotNull(order.id)).orElseThrow().status)
        verifyNoInteractions(fileService, loginTokenAuthentication)
    }

    @Test
    fun `purge retains an unsettled order and its refund job`() {
        val user = createUser("pending-refund")
        val order = createOrder(user, "PENDING_REFUND", paymentStatus = OrderPaymentStatus.REFUNDING)
        val orderId = requireNotNull(order.id)
        val job = OutboxEvent(aggregateType = "ORDER", aggregateId = orderId, eventType = "PAYMENT_REFUND_REQUESTED")
        entityManager.persist(job)
        entityManager.flush()
        entityManager.clear()

        assertFailsWith<UserStatusException> { userService.purgeUserById(requireNotNull(user.id)) }

        assertTrue(userRepository.existsById(requireNotNull(user.id)))
        assertEquals(OrderPaymentStatus.REFUNDING, orderRepository.findById(orderId).orElseThrow().paymentStatus)
        assertEquals(OutboxEvent.Status.PENDING, entityManager.find(OutboxEvent::class.java, job.id).status)
        verifyNoInteractions(fileService, loginTokenAuthentication)
    }

    @Test
    fun `mixed user batch retains both users carts and support messages`() {
        val withoutOrders = createUser("without-orders")
        val withOrders = createUser("with-orders")
        val variant = createProduct("MIXED_USERS").variants.first()
        val firstCart = createCart(withoutOrders, variant)
        val secondCart = createCart(withOrders, variant)
        val firstMessage = createSupportMessage(withoutOrders)
        val secondMessage = createSupportMessage(withOrders)
        val order = createOrder(withOrders, "MIXED", paymentStatus = OrderPaymentStatus.REFUND_FAILED)
        val item = createOrderItem(order, variant)
        val ids = listOf(requireNotNull(withoutOrders.id), requireNotNull(withOrders.id))
        entityManager.flush()
        entityManager.clear()

        assertFailsWith<UserStatusException> { userService.purgeUsersByIds(ids + ids.first()) }

        entityManager.flush()
        entityManager.clear()
        ids.forEach { assertTrue(userRepository.existsById(it)) }
        listOf(firstCart, secondCart).forEach { assertTrue(cartRepository.existsById(requireNotNull(it.id))) }
        listOf(firstMessage, secondMessage).forEach {
            assertNotNull(entityManager.find(SupportTicket::class.java, requireNotNull(it.ticket?.id)))
            assertNotNull(entityManager.find(SupportTicketMessage::class.java, requireNotNull(it.id)))
        }
        assertTrue(orderRepository.existsById(requireNotNull(order.id)))
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
        verifyNoInteractions(fileService, loginTokenAuthentication)
    }

    @Test
    fun `ordinary customer without orders can still be purged with cart ticket and customer attachments`() {
        val user = createUser("purge")
        val variant = createProduct("PURGE_USER").variants.first()
        val cart = createCart(user, variant)
        val message = createSupportMessage(user)
        val userId = requireNotNull(user.id)
        val ticketId = requireNotNull(message.ticket?.id)
        val file = StoredFile(ownerId = userId, storedFilename = "customer-note.txt", relativePath = "customer-note.txt")
            .also(entityManager::persist)
        val attachment = SupportTicketMessageAttachment(message = message, file = file).also(entityManager::persist)
        entityManager.flush()
        entityManager.clear()

        assertTrue(userService.purgeUserById(userId))

        entityManager.flush()
        entityManager.clear()
        assertFalse(userRepository.existsById(userId))
        assertFalse(cartRepository.existsById(requireNotNull(cart.id)))
        assertNull(entityManager.find(SupportTicket::class.java, ticketId))
        assertNull(entityManager.find(SupportTicketMessage::class.java, requireNotNull(message.id)))
        assertNull(entityManager.find(SupportTicketMessageAttachment::class.java, requireNotNull(attachment.id)))
        assertTrue(variantRepository.existsById(requireNotNull(variant.id)))
        verify(fileService).deleteAllByOwnerIds(listOf(userId))
        verify(loginTokenAuthentication).revokeAll(userId)
    }

    @Test
    fun `staff with historical replies retains account and attachments in other customers tickets`() {
        val staffId = requireNotNull(createUser("retired-staff").id)
        val customer = createUser("retained-ticket-customer", Status.ACTIVE)
        val ticket = requireNotNull(createSupportMessage(customer).ticket)
        val reply = SupportTicketMessage(
            ticket = ticket,
            senderId = staffId,
            senderType = SupportTicketMessageSender.ADMIN,
            content = "Historical reply",
        ).also(entityManager::persist)
        val file = StoredFile(ownerId = staffId, storedFilename = "retained-reply.txt", relativePath = "retained-reply.txt")
            .also(entityManager::persist)
        val attachment = SupportTicketMessageAttachment(message = reply, file = file).also(entityManager::persist)
        val replyId = requireNotNull(reply.id)
        val attachmentId = requireNotNull(attachment.id)
        entityManager.flush()
        entityManager.clear()

        assertFailsWith<UserStatusException> { userService.purgeUserById(staffId) }
        entityManager.flush()
        entityManager.clear()

        assertTrue(userRepository.existsById(staffId))
        assertEquals(staffId, entityManager.find(SupportTicketMessage::class.java, replyId)?.senderId)
        assertEquals(file.id, entityManager.find(SupportTicketMessageAttachment::class.java, attachmentId)?.file?.id)
        assertEquals(setOf(file.id), storedFileRepository.findReferencedTicketAttachmentIds(listOf(file.id)))
    }

    @Test
    fun `users without orders or support history can be purged in one deduplicated batch`() {
        val first = createUser("batch-first")
        val second = createUser("batch-second")
        val ids = listOf(requireNotNull(second.id), requireNotNull(first.id))
        entityManager.flush()
        entityManager.clear()

        assertTrue(userService.purgeUsersByIds(ids + ids.first()))

        entityManager.flush()
        entityManager.clear()
        ids.forEach { assertFalse(userRepository.existsById(it)) }
        verify(fileService).deleteAllByOwnerIds(ids)
        ids.forEach { verify(loginTokenAuthentication).revokeAll(it) }
    }

    @Test
    fun `user with historical orders can still be soft deleted`() {
        val user = createUser("soft-delete", status = Status.ACTIVE)
        val order = createOrder(user, "SOFT", paymentStatus = OrderPaymentStatus.PROCESSING)
        val userId = requireNotNull(user.id)
        entityManager.clear()

        assertTrue(userService.deleteUserById(userId))

        entityManager.flush()
        entityManager.clear()
        val deleted = userRepository.findById(userId).orElseThrow()
        assertEquals(Status.DELETED, deleted.status)
        assertFalse(deleted.enabled)
        assertEquals(1L, deleted.authVersion)
        assertTrue(orderRepository.existsById(requireNotNull(order.id)))
        verifyNoInteractions(fileService, loginTokenAuthentication)
    }

    @ParameterizedTest
    @EnumSource(OrderPaymentStatus::class)
    fun `historical product references block permanent deletion for every payment state`(
        paymentStatus: OrderPaymentStatus,
    ) {
        val user = createUser("product-history")
        val product = createProduct("PRODUCT_HISTORY")
        val variant = product.variants.first()
        val order = createOrder(user, "PRODUCT", paymentStatus = paymentStatus)
        val item = createOrderItem(order, variant)
        val cart = createCart(user, variant)
        val review = createReview(user, product)
        val productId = requireNotNull(product.id)
        entityManager.flush()
        entityManager.clear()

        val error = assertFailsWith<ParamErrorException> { productService.permanentlyDelete(listOf(productId)) }

        assertTrue(error.message.orEmpty().contains("历史订单"))
        entityManager.flush()
        entityManager.clear()
        assertNotNull(productRepository.findById(productId).orElseThrow().deletedAt)
        assertTrue(variantRepository.existsById(requireNotNull(variant.id)))
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
        assertTrue(cartRepository.existsItemByVariantId(requireNotNull(variant.id)))
        assertTrue(cartRepository.existsById(requireNotNull(cart.id)))
        assertNotNull(entityManager.find(CustomerReview::class.java, requireNotNull(review.id)))
    }

    @Test
    fun `mixed product batch preserves unreferenced product and its cart and reviews`() {
        val user = createUser("product-batch")
        val unused = createProduct("UNUSED")
        val used = createProduct("USED")
        val unusedVariant = unused.variants.first()
        val usedVariant = used.variants.first()
        createCart(user, unusedVariant)
        val review = createReview(user, unused)
        val item = createOrderItem(createOrder(user, "PRODUCT_BATCH"), usedVariant)
        val ids = listOf(requireNotNull(unused.id), requireNotNull(used.id))
        entityManager.flush()
        entityManager.clear()

        assertFailsWith<ParamErrorException> { productService.permanentlyDelete(ids) }

        entityManager.flush()
        entityManager.clear()
        ids.forEach { assertTrue(productRepository.existsById(it)) }
        assertTrue(variantRepository.existsById(requireNotNull(unusedVariant.id)))
        assertTrue(variantRepository.existsById(requireNotNull(usedVariant.id)))
        assertTrue(cartRepository.existsItemByVariantId(requireNotNull(unusedVariant.id)))
        assertNotNull(entityManager.find(CustomerReview::class.java, requireNotNull(review.id)))
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
    }

    @Test
    fun `unreferenced archived product can still be permanently deleted with SKU cart items and reviews`() {
        val user = createUser("product-purge")
        val product = createProduct("PRODUCT_PURGE")
        val variant = product.variants.first()
        val cart = createCart(user, variant)
        val review = createReview(user, product)
        entityManager.flush()
        entityManager.clear()

        assertEquals(1, productService.permanentlyDelete(listOf(requireNotNull(product.id))))

        entityManager.flush()
        entityManager.clear()
        assertFalse(productRepository.existsById(requireNotNull(product.id)))
        assertFalse(variantRepository.existsById(requireNotNull(variant.id)))
        assertFalse(cartRepository.existsItemByVariantId(requireNotNull(variant.id)))
        assertTrue(cartRepository.existsById(requireNotNull(cart.id)))
        assertNull(entityManager.find(CustomerReview::class.java, requireNotNull(review.id)))
    }

    @Test
    fun `historically referenced SKU cannot be removed directly`() {
        val user = createUser("sku-delete")
        val product = createProduct("SKU_DELETE", archived = false, variantCount = 2)
        val variant = product.variants.first()
        val item = createOrderItem(createOrder(user, "SKU_DELETE"), variant)
        entityManager.clear()

        val error = assertFailsWith<ParamErrorException> { variantService.delete(requireNotNull(variant.id)) }

        assertTrue(error.message.orEmpty().contains("订单"))
        entityManager.flush()
        entityManager.clear()
        assertTrue(variantRepository.existsById(requireNotNull(variant.id)))
        assertEquals(2, variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(requireNotNull(product.id)).size)
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
    }

    @Test
    fun `SKU replacement preserves all variants when one removed SKU has an historical order`() {
        val user = createUser("sku-replace")
        val product = createProduct("SKU_REPLACE", archived = false, variantCount = 3)
        val variants = product.variants.toList()
        val item = createOrderItem(createOrder(user, "SKU_REPLACE"), variants[1])
        val retained = variants.last()
        val input = ProductVariantInput(
            id = retained.id,
            sku = retained.sku,
            size = retained.size,
            color = retained.color,
            price = retained.price,
            warehouseVolume = retained.warehouseVolume,
            status = retained.status,
            displayOrder = retained.displayOrder,
            attributes = emptyList(),
        )
        entityManager.clear()

        val error = assertFailsWith<ParamErrorException> {
            variantService.replaceAll(requireNotNull(product.id), listOf(input))
        }

        assertTrue(error.message.orEmpty().contains("订单"))
        entityManager.flush()
        entityManager.clear()
        assertEquals(
            variants.map { it.id },
            variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(requireNotNull(product.id)).map { it.id },
        )
        assertTrue(itemRepository.existsById(requireNotNull(item.id)))
    }

    private fun createUser(key: String, status: Status = Status.DELETED): User =
        userRepository.saveAndFlush(
            User(
                username = "protection-$key",
                email = "protection-$key@example.com",
                password = "encoded-password",
                status = status,
                enabled = status == Status.ACTIVE,
            ),
        )

    private fun createProduct(key: String, archived: Boolean = true, variantCount: Int = 1): Product {
        val type = ProductType(code = key, name = "Deletion protection $key")
        entityManager.persist(type)
        val product = Product(
            productType = type,
            name = "Deletion protection $key",
            status = Product.Status.INACTIVE,
            deletedAt = if (archived) LocalDateTime.of(2026, 11, 21, 12, 0) else null,
        )
        repeat(variantCount) { index ->
            product.addVariant(
                ProductVariant(
                    sku = "$key-$index",
                    color = "Blue $index",
                    price = BigDecimal("39.90"),
                    warehouseVolume = 5,
                    status = ProductVariant.Status.INACTIVE,
                    optionSignature = "$key-$index",
                    displayOrder = index,
                ),
            )
        }
        return productRepository.saveAndFlush(product)
    }

    private fun createOrder(
        user: User,
        key: String,
        paymentStatus: OrderPaymentStatus = OrderPaymentStatus.PAID,
        status: OrderStatus = when (paymentStatus) {
            OrderPaymentStatus.PENDING_PAYMENT, OrderPaymentStatus.PROCESSING -> OrderStatus.PENDING_PAYMENT
            OrderPaymentStatus.REFUNDING -> OrderStatus.REFUNDING
            OrderPaymentStatus.REFUNDED -> OrderStatus.REFUNDED
            OrderPaymentStatus.CANCELLED, OrderPaymentStatus.REFUND_FAILED -> OrderStatus.CANCELLED
            else -> OrderStatus.COMPLETED
        },
    ): OrderEntity = orderRepository.saveAndFlush(
        OrderEntity(
            orderNo = "PROTECT-$key",
            customerId = requireNotNull(user.id),
            status = status,
            paymentStatus = paymentStatus,
            itemsSubtotal = BigDecimal("39.90"),
            totalAmount = BigDecimal("39.90"),
            shippingAddress = OrderShippingAddress(
                name = "Deletion protection",
                phone = "+12025550123",
                country = "US",
                city = "Austin",
                address1 = "1 Test Street",
            ),
        ),
    )

    private fun createOrderItem(order: OrderEntity, variant: ProductVariant): OrderItem =
        itemRepository.saveAndFlush(
            OrderItem(
                order = order,
                productId = requireNotNull(variant.product?.id),
                variantId = requireNotNull(variant.id),
                sku = variant.sku,
                productSnapshot = "{}",
                unitPrice = variant.price,
                quantity = 1,
                lineTotal = variant.price,
            ),
        )

    private fun createCart(user: User, variant: ProductVariant): ShoppingCart =
        cartRepository.saveAndFlush(ShoppingCart(customer = user).apply { add(CartItem(variant = variant)) })

    private fun createSupportMessage(user: User): SupportTicketMessage {
        val ticket = SupportTicket(
            customerId = requireNotNull(user.id),
            subject = "Preserve support history",
            content = "Keep until no historical orders remain",
        )
        entityManager.persist(ticket)
        val message = SupportTicketMessage(ticket = ticket, senderId = requireNotNull(user.id), content = "History")
        entityManager.persist(message)
        return message
    }

    private fun createReview(user: User, product: Product): CustomerReview =
        CustomerReview(product = product, customerId = requireNotNull(user.id), content = "Keep review history")
            .also(entityManager::persist)
}
