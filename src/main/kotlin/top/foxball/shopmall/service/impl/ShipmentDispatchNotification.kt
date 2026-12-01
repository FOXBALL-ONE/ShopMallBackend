package top.foxball.shopmall.service.impl

import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Service
import org.springframework.web.util.HtmlUtils
import org.springframework.web.util.UriComponentsBuilder
import top.foxball.shopmall.config.OrderMailProperties
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.Status
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.UserRepository
import java.net.URI
import java.net.URLEncoder
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets

/** Prepares a dispatch notice before the outbox records the SMTP attempt. */
@Service
class ShipmentDispatchNotification(
    private val mailSender: JavaMailSender,
    private val shipmentRepository: ShipmentRepository,
    private val orderRepository: OrderRepository,
    private val userRepository: UserRepository,
    private val properties: OrderMailProperties,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
    @Value("\${stripe.checkout.storefront-base-url:http://localhost:3000}") private val storefrontBaseUrl: String,
    @Value("\${shopmall.mail.shipment-dispatch.enabled:true}") private val enabled: Boolean,
) {
    private val template = ClassPathResource("templates/mail/shipment-dispatched.html")
        .inputStream
        .bufferedReader(StandardCharsets.UTF_8)
        .use { it.readText() }
    private val templateToken = Regex("\\{\\{[a-z_]+}}")

    fun send(shipmentId: Long) {
        val send = prepare(shipmentId, null) ?: return
        try {
            send()
        } catch (ex: Exception) {
            throw IllegalStateException("Unable to send dispatch notification for shipment $shipmentId", ex)
        }
    }

    fun prepare(shipmentId: Long, attemptId: String?): (() -> Unit)? {
        if (!enabled) return null

        val shipment = shipmentRepository.findById(shipmentId).orElseThrow {
            IllegalStateException("Cannot send dispatch notification for missing shipment $shipmentId")
        }
        if (shipment.status in setOf(ShipmentStatus.CANCELLED, ShipmentStatus.DELETED)) return null
        if (shipment.status !in setOf(
                ShipmentStatus.IN_TRANSIT,
                ShipmentStatus.OUT_FOR_DELIVERY,
                ShipmentStatus.DELIVERED,
            )
        ) return null

        val order = orderRepository.findById(shipment.orderId).orElseThrow {
            IllegalStateException("Cannot send dispatch notification for missing order ${shipment.orderId}")
        }
        if (order.status == OrderStatus.DELETED) return null

        val customer = userRepository.findById(order.customerId).orElseThrow {
            IllegalStateException("Cannot send dispatch notification for missing customer ${order.customerId}")
        }
        if (customer.status == Status.DELETED) return null

        data class DispatchCopy(
            val language: String,
            val subject: String,
            val greeting: String,
            val heading: String,
            val dispatched: String,
            val shipment: String,
            val trackingNumber: String,
            val trackingLink: String,
        )

        val locale = customer.locale?.trim()?.replace('_', '-')?.lowercase()
        val copy = when {
            locale == "zh-cn" || locale == "zh" || locale == "zh-hans" -> DispatchCopy(
                language = "zh-CN",
                subject = "包裹已发出",
                greeting = "您好，",
                heading = "您的包裹正在运送途中",
                dispatched = "订单 {{order_no}} 中的一个包裹已发出。",
                shipment = "运单号：{{shipment_no}}",
                trackingNumber = "物流追踪号：{{tracking_no}}",
                trackingLink = "查看物流",
            )
            locale == "ru" || locale?.startsWith("ru-") == true -> DispatchCopy(
                language = "ru",
                subject = "Посылка отправлена",
                greeting = "Здравствуйте,",
                heading = "Ваша посылка уже в пути",
                dispatched = "Одна из посылок заказа {{order_no}} отправлена.",
                shipment = "Номер отправления: {{shipment_no}}",
                trackingNumber = "Номер отслеживания: {{tracking_no}}",
                trackingLink = "Отследить посылку",
            )
            else -> DispatchCopy(
                language = "en",
                subject = "Shipment dispatched",
                greeting = "Hello,",
                heading = "Your shipment is on its way",
                dispatched = "A shipment from order {{order_no}} has been dispatched.",
                shipment = "Shipment: {{shipment_no}}",
                trackingNumber = "Tracking number: {{tracking_no}}",
                trackingLink = "View shipment tracking",
            )
        }

        val storefrontUri = try {
            URI(storefrontBaseUrl.trim())
        } catch (_: URISyntaxException) {
            null
        }
        val trackingUrl = storefrontUri?.takeIf {
            it.isAbsolute && it.host?.contains('.') == true && it.userInfo == null && it.query == null &&
                it.fragment == null && it.scheme.equals("https", ignoreCase = true)
        }?.let {
            UriComponentsBuilder.fromUri(it)
                .path("/account/logistics")
                .queryParam("order_no", URLEncoder.encode(order.orderNo, StandardCharsets.UTF_8))
                .queryParam("shipment_no", URLEncoder.encode(shipment.shipmentNo, StandardCharsets.UTF_8))
                .build(true)
                .toUriString()
        }
        val dispatched = copy.dispatched.replace("{{order_no}}", order.orderNo)
        val shipmentLine = copy.shipment.replace("{{shipment_no}}", shipment.shipmentNo)
        val trackingLine = shipment.trackingNo?.trim()?.takeIf(String::isNotBlank)?.let {
            copy.trackingNumber.replace("{{tracking_no}}", it)
        }
        val htmlValues = mapOf(
            "{{lang}}" to copy.language,
            "{{greeting}}" to copy.greeting,
            "{{heading}}" to copy.heading,
            "{{dispatched}}" to HtmlUtils.htmlEscape(dispatched),
            "{{shipment}}" to HtmlUtils.htmlEscape(shipmentLine),
            "{{tracking_line}}" to trackingLine?.let { "<p>${HtmlUtils.htmlEscape(it)}</p>" }.orEmpty(),
            "{{tracking_link}}" to trackingUrl?.let {
                "<p><a href=\"${HtmlUtils.htmlEscape(it)}\">${HtmlUtils.htmlEscape(copy.trackingLink)}</a></p>"
            }.orEmpty(),
        )
        val html = templateToken.replace(template) { htmlValues.getValue(it.value) }

        val text = buildString {
            appendLine("PELISSA ${copy.subject}")
            appendLine()
            appendLine(copy.greeting)
            appendLine(dispatched)
            appendLine(shipmentLine)
            trackingLine?.let { appendLine(it) }
            trackingUrl?.let { appendLine("${copy.trackingLink}: $it") }
        }

        val message = try {
            val message = mailSender.createMimeMessage()
            MimeMessageHelper(message, true, "UTF-8").apply {
                setTo(customer.email)
                setFrom(properties.from.ifBlank { mailUsername })
                setSubject("${properties.subjectPrefix} | ${copy.subject} · ${order.orderNo}")
                setText(text, html)
            }
            attemptId?.let { message.setHeader("X-Outbox-Attempt-Id", it) }
            message.saveChanges()
            message
        } catch (ex: Exception) {
            throw IllegalStateException("Unable to prepare dispatch notification for shipment ${shipment.shipmentNo}", ex)
        }
        return { mailSender.send(message) }
    }
}
