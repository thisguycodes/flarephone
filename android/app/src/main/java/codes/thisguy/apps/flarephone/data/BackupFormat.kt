package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Message
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable

/** The texts and calls of one month (UTC), as JSON in a backup. Fields are only ever added. */
@Serializable
class BackedUpMonth(val messages: List<BackedUpMessage>, val calls: List<CallInfo>) {
    companion object {
        /** By name, such as `2026-12`. */
        fun split(messages: List<BackedUpMessage>, calls: List<CallInfo>): Map<String, BackedUpMonth> {
            val messagesByMonth = messages.groupBy { monthOf(it.message.sentAt) }
            val callsByMonth = calls.groupBy { monthOf(it.startedAt) }
            return (messagesByMonth.keys + callsByMonth.keys).associateWith {
                BackedUpMonth(messagesByMonth[it].orEmpty(), callsByMonth[it].orEmpty())
            }
        }

        private fun monthOf(time: Long) = YearMonth.from(Instant.ofEpochMilli(time).atOffset(ZoneOffset.UTC)).toString()
    }
}

@Serializable
class BackedUpMessage(val message: Message, val read: Boolean)

/** A call as it is in a backup. Without an [endedAt] its end was not known then. */
@Serializable
data class CallInfo(
    val callId: String,
    val direction: CallDirection,
    val lineId: String,
    val from: String,
    val to: String,
    val endReason: CallEndReason? = null,
    val startedAt: Long,
    val answeredAt: Long? = null,
    val endedAt: Long? = null,
)

/**
 * Names, encrypts and opens the files of the backups that belong to one key. A file is a version byte, 12
 * random bytes and the content with AES-256-GCM; everything but pictures is compressed before. The name is
 * authenticated, too, so that files cannot be swapped.
 */
class BackupCipher(key: ByteArray) {
    private val fileKey = SecretKeySpec(hmac(key, "file".toByteArray()), "AES")
    private val compareKey = hmac(key, "compare".toByteArray())

    /** Of the key. The names of all its files start with it. */
    val id = hmac(key, "id".toByteArray()).copyOf(8).toHexString()

    fun keysName(deviceId: String) = "$id.$deviceId.keys"
    fun monthName(deviceId: String, month: String) = "$id.$deviceId.$month"
    fun pictureName(messageId: String, position: Int) = "$id.file.$messageId.$position"

    /** Holds the key of [other], which this phone or another one has used before. */
    fun olderKeyName(other: BackupCipher) = "$id.${other.id}.older"

    fun owns(name: String) = name.startsWith("$id.")

    /** The device of a [keysName] of this key. */
    fun deviceOfKeys(name: String): String? = if (owns(name) && name.endsWith(".keys")) name.split('.')[1] else null

    /** The id of the older key in an [olderKeyName] of this key. */
    fun idOfOlderKey(name: String): String? = if (owns(name) && name.endsWith(".older")) name.split('.')[1] else null

    /** Whether [name] is the [olderKeyName] of this key under another one. */
    fun isReplacedBy(name: String) = name.endsWith(".$id.older")

    fun isMonth(name: String) = owns(name) && MONTH.matches(name)

    /** Tells whether two contents differ. Not a plain hash, against which guesses could be tested. */
    fun mac(name: String, content: ByteArray): String = hmac(compareKey, name.toByteArray() + content).toHexString()

    fun seal(name: String, content: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        val plain = if (isPicture(name)) {
            content
        } else {
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(content) } }.toByteArray()
        }
        return byteArrayOf(VERSION) + nonce + cipher(Cipher.ENCRYPT_MODE, name, nonce).doFinal(plain)
    }

    @Throws(GeneralSecurityException::class)
    fun open(name: String, sealed: ByteArray): ByteArray {
        val start = 1 + NONCE_BYTES
        if (sealed.size < start || sealed[0] != VERSION) throw GeneralSecurityException("not a backup of this version")
        val plain = cipher(Cipher.DECRYPT_MODE, name, sealed.copyOfRange(1, start)).doFinal(sealed, start, sealed.size - start)
        return if (isPicture(name)) plain else GZIPInputStream(plain.inputStream()).use { it.readBytes() }
    }

    private fun isPicture(name: String) = name.startsWith("$id.file.")

    private fun cipher(mode: Int, name: String, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, fileKey, GCMParameterSpec(128, nonce))
        updateAAD(name.toByteArray())
    }

    companion object {
        const val KEY_BYTES = 32
        private const val VERSION: Byte = 1
        private const val NONCE_BYTES = 12
        private val MONTH = Regex(""".+\.\d{4}-\d{2}""")

        private fun hmac(key: ByteArray, content: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(content)
    }
}
