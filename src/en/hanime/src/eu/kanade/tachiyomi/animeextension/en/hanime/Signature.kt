package eu.kanade.tachiyomi.animeextension.en.hanime

import java.security.MessageDigest

/**
 * A hanime.tv API signature bundle.
 *
 * @property signature 64-character lowercase hex SHA-256 digest sent as `x-signature`.
 * @property time Unix timestamp (seconds) sent as `x-time`.
 */
data class Signature(
    val signature: String,
    val time: String,
)

/**
 * Computes the hanime.tv API signature natively.
 *
 * The site's WASM signer produces `SHA256("{ts},Xkdi29,https://hanime.tv,mn2,{ts}")`,
 * so the same digest can be computed directly without a WASM runtime.
 */
object HanimeSignature {

    private const val SALT_1 = "Xkdi29"
    private const val ORIGIN = "https://hanime.tv"
    private const val SALT_2 = "mn2"

    fun generate(nowSeconds: Long = System.currentTimeMillis() / 1000L): Signature {
        val timestamp = nowSeconds.toString()
        val input = "$timestamp,$SALT_1,$ORIGIN,$SALT_2,$timestamp"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return Signature(signature = digest.toHex(), time = timestamp)
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        "%02x".format(byte.toInt() and 0xFF)
    }
}
