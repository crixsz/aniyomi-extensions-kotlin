package eu.kanade.tachiyomi.animeextension.en.hanime

import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals and opens the "insecure message" tokens used by
 * `POST /api/v11/handshake`.
 *
 * Wire format (Base64 of a JSON envelope):
 * ```
 * {"v":1,"alg":"AES-256-GCM","iv":"<b64>","tag":"<b64>","data":"<b64>"}
 * ```
 *
 * Key: `SHA-256("htv-insecure-handshake-v1")`, AAD: `"htv-insecure-v1"`.
 */
object HandshakeCipher {

    private const val KEY_SEED = "htv-insecure-handshake-v1"
    private const val AAD = "htv-insecure-v1"

    private const val GCM_IV_LENGTH_BYTES = 12
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val key: ByteArray by lazy {
        MessageDigest.getInstance("SHA-256").digest(KEY_SEED.toByteArray(Charsets.UTF_8))
    }

    fun seal(payload: String): String {
        val iv = ByteArray(GCM_IV_LENGTH_BYTES).also { SecureRandom().nextBytes(it) }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))

        // JCA GCM output is ciphertext || tag; the envelope carries them separately.
        val ctWithTag = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        val ciphertext = ctWithTag.copyOfRange(0, ctWithTag.size - GCM_TAG_LENGTH_BYTES)
        val tag = ctWithTag.copyOfRange(ctWithTag.size - GCM_TAG_LENGTH_BYTES, ctWithTag.size)

        val envelope = buildJsonObject {
            put("v", 1)
            put("alg", "AES-256-GCM")
            put("iv", encode(iv))
            put("tag", encode(tag))
            put("data", encode(ciphertext))
        }.toString()

        return encode(envelope.toByteArray(Charsets.UTF_8))
    }

    fun open(token: String): String {
        val envelope = json.parseToJsonElement(decodeToString(token)).jsonObject

        val iv = decode(envelope.getValue("iv").jsonPrimitive.content)
        require(iv.size == GCM_IV_LENGTH_BYTES) { "Unexpected IV length: ${iv.size}" }
        val tag = decode(envelope.getValue("tag").jsonPrimitive.content)
        val data = decode(envelope.getValue("data").jsonPrimitive.content)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))

        return String(cipher.doFinal(data + tag), Charsets.UTF_8)
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(input: String): ByteArray = Base64.decode(normalize(input), Base64.DEFAULT)

    private fun decodeToString(token: String): String = String(decode(token), Charsets.UTF_8)

    /** The site accepts base64url and unpadded values, so normalize before decoding. */
    private fun normalize(input: String): String = input
        .replace('-', '+')
        .replace('_', '/')
        .padEnd(((input.length + 3) / 4) * 4, '=')
}
