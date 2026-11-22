package top.foxball.shopmall.service.payMent.alipay

import com.alipay.api.FileItem
import com.alipay.api.internal.util.AbstractHttpClient
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

internal class AlipayHttpsTransport(private val gateway: URI) : AbstractHttpClient() {
    private val socketFactory = SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory

    override fun doPost(
        url: String,
        params: Map<String, String>,
        charset: String,
        headers: Map<String, String>?,
    ): String {
        val target = URI.create(url)
        if (charset != ALIPAY_CHARSET || !target.matchesAlipayGateway(gateway)) {
            throw IOException("Invalid Alipay transport target")
        }
        val body = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, Charsets.UTF_8)}=${URLEncoder.encode(value, Charsets.UTF_8)}"
        }.toByteArray(Charsets.UTF_8)
        val connection = target.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            connection.sslSocketFactory = socketFactory
            connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> false }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeout
            connection.readTimeout = readTimeout
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != 200) throw IOException("Unexpected Alipay HTTP status")
            val response = connection.inputStream.use { it.readNBytes(MAX_RESPONSE_BYTES + 1) }
            if (response.size > MAX_RESPONSE_BYTES) throw IOException("Alipay response exceeds limit")
            return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(response)).toString()
        } finally {
            connection.disconnect()
        }
    }

    override fun doPost(
        url: String,
        params: Map<String, String>,
        fileParams: Map<String, FileItem>,
        charset: String,
        headers: Map<String, String>?,
    ): String = throw IOException("Alipay payments do not support file uploads")

    private companion object {
        const val MAX_RESPONSE_BYTES = 262_144
    }
}

internal fun URI.matchesAlipayGateway(gateway: URI): Boolean =
    scheme == "https" && rawAuthority == gateway.rawAuthority &&
        rawPath == gateway.rawPath && rawFragment == null
