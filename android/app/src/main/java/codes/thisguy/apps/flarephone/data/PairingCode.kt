package codes.thisguy.apps.flarephone.data

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * What the new phone shows and the other one scans: the hash of its public key, which the other one gets from the backend,
 * and a [secret] that is nowhere else. Both are 16 bytes in hex. Never log it.
 */
class PairingCode private constructor(private val hash: String, private val secret: String) {
    /** [publicKey] as in [codes.thisguy.apps.flarephone.backend.SealingKey]. */
    constructor(publicKey: String) : this(hashOf(publicKey), ByteArray(16).also(SecureRandom()::nextBytes).toHexString())

    /** Both as one decimal number: a QR code has less room for anything else. */
    val digits: String get() = BigInteger(hash + secret, 16).toString().padStart(DIGITS, '0')

    /** Part of the encryption: only who has seen the code can make a file that opens. */
    val purpose: String get() = "flarephone/history/1/$secret"

    /** See [codes.thisguy.apps.flarephone.backend.Sealing.keyId], which is a shorter piece of the same hash. */
    val keyId: String get() = hash.take(16)

    fun isFor(publicKey: String) = hashOf(publicKey) == hash

    companion object {
        const val ADDRESS = "https://flarephone.app/pair#"
        private const val DIGITS = 78

        // Not \d, which on Android means the digits of every script. More digits may follow: they draw the picture.
        private val LINK = Regex(Regex.escape(ADDRESS) + "([0-9]{$DIGITS})[0-9]*")

        /** Null if [link] is something else. */
        fun parse(link: String): PairingCode? {
            val number = BigInteger(LINK.matchEntire(link)?.groupValues?.get(1) ?: return null)
            if (number.bitLength() > 256) return null
            val hex = number.toString(16).padStart(64, '0')
            return PairingCode(hex.take(32), hex.drop(32))
        }

        private fun hashOf(publicKey: String) =
            MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(publicKey)).copyOf(16).toHexString()
    }
}
