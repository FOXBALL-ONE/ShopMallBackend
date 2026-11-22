package top.foxball.shopmall.controller

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import top.foxball.shopmall.service.payMent.alipay.AlipayProperties
import java.net.URLDecoder

@RestController
@ConditionalOnProperty(prefix = "alipay", name = ["enabled", "webhook-enabled"], havingValue = "true")
class AlipayWebhookController(private val payments: AlipayOrderPaymentService) {
    @PostMapping(
        AlipayProperties.WEBHOOK_PATH,
        consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE],
        produces = [MediaType.TEXT_PLAIN_VALUE],
    )
    fun webhook(request: HttpServletRequest): ResponseEntity<String> {
        val respond = ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN)
        return try {
            if (request.queryString != null || request.contentLengthLong > MAX_FORM_BYTES ||
                request.characterEncoding?.equals("UTF-8", ignoreCase = true) == false
            ) return respond.body("failure")
            val payload = request.inputStream.use { it.readNBytes(MAX_FORM_BYTES + 1) }
            if (payload.isEmpty() || payload.size > MAX_FORM_BYTES) return respond.body("failure")
            val pairs = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(payload)).toString().split('&')
            if (pairs.size > MAX_FIELDS) return respond.body("failure")
            val fields = linkedMapOf<String, String>()
            for (pair in pairs) {
                val separator = pair.indexOf('=')
                if (separator <= 0) return respond.body("failure")
                val name = URLDecoder.decode(pair.substring(0, separator), Charsets.UTF_8)
                val value = URLDecoder.decode(pair.substring(separator + 1), Charsets.UTF_8)
                if (!FIELD_NAME.matches(name) || value.length > MAX_VALUE_LENGTH || fields.putIfAbsent(name, value) != null) {
                    return respond.body("failure")
                }
            }
            respond.body(if (payments.acceptWebhook(fields)) "success" else "failure")
        } catch (_: IllegalArgumentException) {
            respond.body("failure")
        } catch (ex: Exception) {
            logger.warn("Alipay notification processing failed: {}", ex.javaClass.simpleName)
            ResponseEntity.internalServerError().contentType(MediaType.TEXT_PLAIN).body("failure")
        }
    }

    private companion object {
        const val MAX_FORM_BYTES = 65536
        const val MAX_FIELDS = 64
        const val MAX_VALUE_LENGTH = 16384
        val FIELD_NAME = Regex("[A-Za-z0-9_]{1,64}")
        val logger = LoggerFactory.getLogger(AlipayWebhookController::class.java)
    }
}
