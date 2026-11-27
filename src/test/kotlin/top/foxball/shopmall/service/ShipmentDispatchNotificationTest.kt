package top.foxball.shopmall.service

import jakarta.mail.Multipart
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.mail.javamail.JavaMailSender
import top.foxball.shopmall.config.OrderMailProperties
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.User
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.UserRepository
import top.foxball.shopmall.service.impl.ShipmentDispatchNotification
import java.util.Optional
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShipmentDispatchNotificationTest {
    private val mailSender = mock(JavaMailSender::class.java)
    private val shipmentRepository = mock(ShipmentRepository::class.java)
    private val orderRepository = mock(OrderRepository::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val service = ShipmentDispatchNotification(
        mailSender,
        shipmentRepository,
        orderRepository,
        userRepository,
        OrderMailProperties(from = "orders@pelissa.example"),
        "fallback@pelissa.example",
        "https://shop.pelissa.example/",
        true,
    )

    @Test
    fun `sends a minimal escaped dispatch notice with a storefront tracking link`() {
        val shipment = shipment()
        val orderNo = "ORDER-<7>&?"
        val order = OrderEntity(id = 7, orderNo = orderNo, customerId = 12, status = OrderStatus.SHIPPED)
        val customer = User(id = 12, email = "ava@example.com", username = "ava", password = "encoded", firstName = "Ava <One>")
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(orderRepository.findById(7)).thenReturn(Optional.of(order))
        `when`(userRepository.findById(12)).thenReturn(Optional.of(customer))
        `when`(mailSender.createMimeMessage()).thenReturn(message)

        service.send(10)
        message.saveChanges()

        assertEquals("PELISSA | Shipment dispatched · $orderNo", message.subject)
        assertEquals("ava@example.com", message.allRecipients.single().toString())
        assertEquals("orders@pelissa.example", message.from.single().toString())
        val parts = textParts(message.content)
        val plaintext = parts.first { it.startsWith("PELISSA Shipment dispatched") }
        val html = parts.first { it.contains("<html") }
        val trackingUrl = "https://shop.pelissa.example/account/logistics?order_no=ORDER-%3C7%3E%26%3F&shipment_no=SHP-42"
        assertTrue(plaintext.contains("View shipment tracking: $trackingUrl"))
        assertTrue(html.contains("href=\"https://shop.pelissa.example/account/logistics?order_no=ORDER-%3C7%3E%26%3F&amp;shipment_no=SHP-42\""))
        assertTrue(plaintext.contains("A shipment from order $orderNo has been dispatched."))
        assertTrue(html.contains("<p>A shipment from order ORDER-&lt;7&gt;&amp;? has been dispatched.</p>"))
        assertTrue(html.contains("TRK-42&amp;next"))
        assertTrue(plaintext.contains("Hello,"))
        assertTrue(html.contains("<p>Hello,</p>"))
        assertFalse(plaintext.contains("Ava"))
        assertFalse(html.contains("Ava"))
        assertFalse(html.contains("https://carrier.example"))
        verify(mailSender).send(message)
    }

    @Test
    fun `omits the tracking number field when carrier tracking has not been assigned`() {
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment(trackingNo = null)))
        `when`(orderRepository.findById(7)).thenReturn(
            Optional.of(OrderEntity(id = 7, orderNo = "ORDER-7", customerId = 12, status = OrderStatus.SHIPPED)),
        )
        `when`(userRepository.findById(12)).thenReturn(
            Optional.of(User(id = 12, email = "ava@example.com", username = "ava", password = "encoded")),
        )
        `when`(mailSender.createMimeMessage()).thenReturn(message)

        service.send(10)
        message.saveChanges()

        val parts = textParts(message.content)
        assertEquals(2, parts.size)
        assertTrue(parts.all { it.contains("shipment_no=SHP-42") })
        assertTrue(parts.none { it.contains("Tracking number:") })
        verify(mailSender).send(message)
    }

    @Test
    fun `omits a non HTTPS storefront link`() {
        val insecureService = ShipmentDispatchNotification(
            mailSender, shipmentRepository, orderRepository, userRepository,
            OrderMailProperties(), "sender@example.com", "http://localhost:3000", true,
        )
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment()))
        `when`(orderRepository.findById(7)).thenReturn(
            Optional.of(OrderEntity(id = 7, orderNo = "ORDER-7", customerId = 12, status = OrderStatus.SHIPPED)),
        )
        `when`(userRepository.findById(12)).thenReturn(
            Optional.of(User(id = 12, email = "ava@example.com", username = "ava", password = "encoded")),
        )
        `when`(mailSender.createMimeMessage()).thenReturn(message)

        insecureService.send(10)
        message.saveChanges()

        assertFalse(textParts(message.content).joinToString("\n").contains("/account/logistics"))
    }

    @Test
    fun `omits a malformed storefront link without failing the notification`() {
        val malformedService = ShipmentDispatchNotification(
            mailSender, shipmentRepository, orderRepository, userRepository,
            OrderMailProperties(), "sender@example.com", "https://[malformed", true,
        )
        val message = MimeMessage(Session.getInstance(Properties()))
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment()))
        `when`(orderRepository.findById(7)).thenReturn(
            Optional.of(OrderEntity(id = 7, orderNo = "ORDER-7", customerId = 12, status = OrderStatus.SHIPPED)),
        )
        `when`(userRepository.findById(12)).thenReturn(
            Optional.of(User(id = 12, email = "ava@example.com", username = "ava", password = "encoded")),
        )
        `when`(mailSender.createMimeMessage()).thenReturn(message)

        malformedService.send(10)
        message.saveChanges()

        assertFalse(textParts(message.content).joinToString("\n").contains("/account/logistics"))
        verify(mailSender).send(message)
    }

    @Test
    fun `renders Chinese and Russian dispatch copy from customer locale`() {
        val order = OrderEntity(id = 7, orderNo = "ORDER-7", customerId = 12, status = OrderStatus.SHIPPED)
        val localizedMessages = listOf(
            Triple("zh-CN", "包裹已发出", "订单 ORDER-7 中的一个包裹已发出。"),
            Triple("ru-RU", "Посылка отправлена", "Одна из посылок заказа ORDER-7 отправлена."),
        )

        localizedMessages.forEach { (locale, subject, dispatchedText) ->
            org.mockito.Mockito.reset(mailSender, shipmentRepository, orderRepository, userRepository)
            val message = MimeMessage(Session.getInstance(Properties()))
            `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment()))
            `when`(orderRepository.findById(7)).thenReturn(Optional.of(order))
            `when`(userRepository.findById(12)).thenReturn(
                Optional.of(
                    User(
                        id = 12,
                        email = "ava@example.com",
                        username = "ava",
                        password = "encoded",
                        locale = locale,
                    ),
                ),
            )
            `when`(mailSender.createMimeMessage()).thenReturn(message)

            service.send(10)
            message.saveChanges()

            assertEquals("PELISSA | $subject · ORDER-7", message.subject)
            val parts = textParts(message.content)
            val plaintext = parts.first { it.startsWith("PELISSA ") }
            val html = parts.first { it.contains("<html") }
            assertTrue(plaintext.contains(dispatchedText))
            assertTrue(html.contains("<html lang=\"${if (locale == "zh-CN") "zh-CN" else "ru"}\">"))
            assertTrue(html.contains(dispatchedText))
            assertTrue(plaintext.contains(if (locale == "zh-CN") "查看物流:" else "Отследить посылку:"))
            verify(mailSender).send(message)
        }
    }

    @Test
    fun `disabled notification does not load records or use mail sender`() {
        ShipmentDispatchNotification(
            mailSender, shipmentRepository, orderRepository, userRepository,
            OrderMailProperties(), "", "https://shop.example", false,
        ).send(10)

        verify(shipmentRepository, never()).findById(10)
        verify(mailSender, never()).createMimeMessage()
    }

    @Test
    fun `cancelled shipment is an idempotent no op`() {
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment(ShipmentStatus.CANCELLED)))

        service.send(10)

        verify(orderRepository, never()).findById(7)
        verify(mailSender, never()).createMimeMessage()
    }

    @Test
    fun `missing shipment is reported for outbox retry`() {
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.empty())

        assertFailsWith<IllegalStateException> { service.send(10) }
        verify(mailSender, never()).createMimeMessage()
    }

    @Test
    fun `mail transport failure propagates for outbox retry`() {
        val shipment = shipment()
        `when`(shipmentRepository.findById(10)).thenReturn(Optional.of(shipment))
        `when`(orderRepository.findById(7)).thenReturn(
            Optional.of(OrderEntity(id = 7, orderNo = "ORDER-7", customerId = 12, status = OrderStatus.SHIPPED)),
        )
        `when`(userRepository.findById(12)).thenReturn(
            Optional.of(User(id = 12, email = "ava@example.com", username = "ava", password = "encoded")),
        )
        `when`(mailSender.createMimeMessage()).thenReturn(MimeMessage(Session.getInstance(Properties())))
        val transportFailure = IllegalStateException("SMTP unavailable")
        doThrow(transportFailure).`when`(mailSender).send(org.mockito.ArgumentMatchers.any(MimeMessage::class.java))

        val failure = assertFailsWith<IllegalStateException> { service.send(10) }
        assertEquals(transportFailure, failure.cause)
    }

    private fun shipment(
        status: ShipmentStatus = ShipmentStatus.IN_TRANSIT,
        trackingNo: String? = "TRK-42&next",
    ) = Shipment(
        id = 10,
        shipmentNo = "SHP-42",
        orderId = 7,
        status = status,
        trackingNo = trackingNo,
        trackingUrl = "https://carrier.example/track/TRK-42",
    )

    private fun textParts(content: Any?): List<String> = when (content) {
        is String -> listOf(content)
        is Multipart -> (0 until content.count).flatMap { index -> textParts(content.getBodyPart(index).content) }
        else -> emptyList()
    }
}
