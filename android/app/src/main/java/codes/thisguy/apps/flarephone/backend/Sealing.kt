package codes.thisguy.apps.flarephone.backend

import android.crypto.hpke.Hpke
import android.crypto.hpke.Message as SealedMessage
import android.crypto.hpke.XdhKeySpec
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable

/**
 * What the backend keeps or pushes for a device is sealed with HPKE (RFC 9180) for a key pair that
 * the device has made. Format, see `x-sealing` in docs/backend-api.yaml: the encapsulated key, the
 * ciphertext, the tag.
 */
object Sealing {
    // The purpose is part of the encryption, so that one kind cannot be passed off as another.
    const val ENTRY = "flarephone/entry/1"
    const val CONTENT = "flarephone/content/1"

    /**
     * The backend's part; in the app for the history that goes to another phone. [aad] is what it belongs to, and opening it
     * takes the same.
     */
    fun seal(publicKey: String, content: ByteArray, purpose: String, aad: String = ""): ByteArray {
        val key = KeyFactory.getInstance(KEM).generatePublic(XdhKeySpec(Base64.getDecoder().decode(publicKey)))
        val sealed = Hpke.getInstance(SUITE).seal(key, purpose.toByteArray(), content, aad.toByteArray())
        return sealed.encapsulated + sealed.ciphertext
    }

    /** Tells which key something was sealed for. */
    fun keyId(publicKey: String): String =
        MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(publicKey)).copyOf(8).toHexString()

    internal const val KEM = "XWING"
    internal const val SUITE = "XWING/HKDF_SHA256/AES_256_GCM"
    internal const val ENCAPSULATED_BYTES = 1_120
    internal const val TAG_BYTES = 16
}

/** A key pair of this device, both halves raw and base64. */
@Serializable
class SealingKey(private val privateKey: String, val publicKey: String) {
    val id: String get() = Sealing.keyId(publicKey)

    /** Throws if [sealed] was made for another key, purpose or [aad], or is damaged. */
    @Throws(GeneralSecurityException::class)
    fun open(sealed: ByteArray, purpose: String, aad: String = ""): ByteArray {
        if (sealed.size < Sealing.ENCAPSULATED_BYTES + Sealing.TAG_BYTES) throw GeneralSecurityException("too short")
        val key = KeyFactory.getInstance(Sealing.KEM).generatePrivate(XdhKeySpec(Base64.getDecoder().decode(privateKey)))
        val message = SealedMessage(
            sealed.copyOf(Sealing.ENCAPSULATED_BYTES), sealed.copyOfRange(Sealing.ENCAPSULATED_BYTES, sealed.size),
        )
        return Hpke.getInstance(Sealing.SUITE).open(key, purpose.toByteArray(), message, aad.toByteArray())
    }

    companion object {
        fun generate(): SealingKey {
            val pair = KeyPairGenerator.getInstance(Sealing.KEM).generateKeyPair()
            val factory = KeyFactory.getInstance(Sealing.KEM)
            // Not getEncoded(): it throws for these keys.
            fun raw(key: java.security.Key) =
                Base64.getEncoder().encodeToString(factory.getKeySpec(key, XdhKeySpec::class.java).key)
            return SealingKey(privateKey = raw(pair.private), publicKey = raw(pair.public))
        }
    }
}

/** The content of [sealed], or null if it is damaged, or is not a [T] this version knows. */
inline fun <reified T> SealingKey.open(sealed: String, purpose: String, aad: String = ""): T? = try {
    BackendJson.decodeFromString<T>(open(Base64.getDecoder().decode(sealed), purpose, aad).decodeToString())
} catch (e: GeneralSecurityException) {
    notReadable(purpose, e)
} catch (e: IllegalArgumentException) { // Not base64, or not the expected JSON.
    notReadable(purpose, e)
}

@PublishedApi
internal fun notReadable(purpose: String, e: Exception): Nothing? {
    // The message of the exception can quote the content.
    Log.w("Sealing", "$purpose not readable: ${e.javaClass.simpleName}")
    return null
}
