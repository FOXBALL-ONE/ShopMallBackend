package top.foxball.shopmall.service

import top.foxball.shopmall.entity.jdbc.CustomerReview
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

object CustomerReviewContentVersion {
    fun of(review: CustomerReview): String {
        val digest = MessageDigest.getInstance("SHA-256")
        listOf(review.id?.toString(), review.rating.toString(), review.title, review.content).forEach { value ->
            if (value == null) {
                digest.update(byteArrayOf(0x7f))
            } else {
                val bytes = value.toByteArray(StandardCharsets.UTF_8)
                digest.update(bytes.size.toString().toByteArray(StandardCharsets.US_ASCII))
                digest.update(byteArrayOf(0))
                digest.update(bytes)
                digest.update(byteArrayOf(0))
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
