package top.foxball.shopmall.controller

import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import top.foxball.shopmall.service.impl.AlipayOrderPaymentService
import kotlin.test.assertEquals

class AlipayWebhookControllerTest {
    private val payments = mock(AlipayOrderPaymentService::class.java)
    private val controller = AlipayWebhookController(payments)

    @Test
    fun `form fields are uniformly decoded before verification and acknowledged as plain text`() {
        val expected = mapOf("sign" to "abc+123=", "subject" to "Shop + Payment")
        `when`(payments.acceptWebhook(expected)).thenReturn(true)
        val result = controller.webhook(request("sign=abc%2B123%3D&subject=Shop+%2B+Payment"))
        assertEquals(200, result.statusCode.value())
        assertEquals(MediaType.TEXT_PLAIN, result.headers.contentType)
        assertEquals("success", result.body)
    }

    @Test
    fun `duplicate decoded fields and query parameters fail before verification`() {
        assertEquals("failure", controller.webhook(request("sign=first&s%69gn=second")).body)
        val queryInjection = request("sign=first").apply { queryString = "sign=second" }
        assertEquals("failure", controller.webhook(queryInjection).body)
        verifyNoInteractions(payments)
    }

    private fun request(body: String) = MockHttpServletRequest().apply {
        method = "POST"
        contentType = MediaType.APPLICATION_FORM_URLENCODED_VALUE
        characterEncoding = "UTF-8"
        setContent(body.toByteArray(Charsets.UTF_8))
    }
}
