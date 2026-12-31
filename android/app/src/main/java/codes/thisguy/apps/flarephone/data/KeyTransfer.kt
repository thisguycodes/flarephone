package codes.thisguy.apps.flarephone.data

import android.os.SystemClock
import android.util.Log
import codes.thisguy.apps.flarephone.backend.BackupKeys
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the new phone shows and the other one scans: the hash of a public key that lies in the user's
 * Drive, and a [secret] that never gets there. Both are 16 bytes in hex. Never log it.
 */
class PairingCode private constructor(private val hash: String, private val secret: String) {
    constructor(publicKey: ByteArray) : this(hashOf(publicKey), ByteArray(16).also(SecureRandom()::nextBytes).toHexString())

    /** Both as one decimal number: a QR code has less room for anything else. */
    val digits: String get() = BigInteger(hash + secret, 16).toString().padStart(DIGITS, '0')

    /** The file in Drive. First it holds the public key, then the reply. */
    val fileName: String get() = PREFIX + hash

    /** Part of the encryption: only who has seen the code can make a reply that opens. */
    val purpose: String get() = "flarephone/backup-key/1/$secret"

    fun isFor(publicKey: ByteArray) = hashOf(publicKey) == hash

    companion object {
        const val ADDRESS = "https://flarephone.app/pair#"
        private const val DIGITS = 78
        private const val PREFIX = "pair."

        // Not \d, which on Android means the digits of every script. More digits may follow: they draw the picture.
        private val LINK = Regex(Regex.escape(ADDRESS) + "([0-9]{$DIGITS})[0-9]*")

        /** Null if [link] is something else. */
        fun parse(link: String): PairingCode? {
            val number = BigInteger(LINK.matchEntire(link)?.groupValues?.get(1) ?: return null)
            if (number.bitLength() > 256) return null
            val hex = number.toString(16).padStart(64, '0')
            return PairingCode(hex.take(32), hex.drop(32))
        }

        fun isFile(name: String) = name.startsWith(PREFIX)

        private fun hashOf(publicKey: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(publicKey).copyOf(16).toHexString()
    }
}

/**
 * Brings the key of the backup from one phone of the user to another: through Drive, sealed for a key pair
 * that only the new phone has, and for a code that the other phone reads from its screen. Neither Drive nor
 * a picture of the code is enough to get the key.
 */
class KeyTransfer(
    private val db: AppDatabase,
    private val identity: Identity,
    private val keys: BackupKeys,
    private val drive: DriveFiles,
    private val restore: Restore,
    /** Runs [Restore]. */
    private val requestRestore: () -> Unit,
    /** Goes on while the phone sleeps. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    enum class Received { DONE, EXPIRED, WRONG_REPLY, NOT_SAVED, NO_CONNECTION, NOT_ALLOWED }

    enum class Sent { DONE, NOT_VALID, NO_KEY, NOT_IN_BACKUP, NO_CONNECTION, NOT_ALLOWED }

    /**
     * Calls [show] with a new code and waits until another phone has answered it, or five minutes. It looks
     * for the answer only while the code is [visible]; the time runs on. Cancelling it makes the code useless.
     */
    suspend fun receive(visible: Flow<Boolean>, show: (PairingCode) -> Unit): Received = withContext(Dispatchers.IO) {
        val pair = SealingKey.generate()
        val publicKey = Base64.getDecoder().decode(pair.publicKey)
        val code = PairingCode(publicKey)
        val file = try {
            drive.list().filter { PairingCode.isFile(it.name) }.forEach { delete(it.id) }
            drive.write(null, code.fileName, mac = "", publicKey)
        } catch (e: DriveNotAllowedException) {
            return@withContext Received.NOT_ALLOWED
        } catch (e: IOException) {
            Log.w(TAG, "No code", e)
            return@withContext Received.NO_CONNECTION
        }
        try {
            show(code)
            val reply = awaitReply(file, publicKey, visible) ?: return@withContext Received.EXPIRED
            val key = try {
                pair.open(reply, code.purpose)
            } catch (e: GeneralSecurityException) {
                return@withContext Received.WRONG_REPLY
            }
            if (key.size == BackupCipher.KEY_BYTES) takeOver(key) else Received.WRONG_REPLY
        } finally {
            withContext(NonCancellable) { delete(file) }
        }
    }

    /** Null once the code has expired. */
    private suspend fun awaitReply(file: String, publicKey: ByteArray, visible: Flow<Boolean>): ByteArray? {
        val end = clock() + VALID_MS
        while (true) {
            withTimeoutOrNull(end - clock()) { visible.first { it } } ?: return null
            // The timeout stands still while the phone sleeps.
            if (clock() >= end) return null
            try {
                drive.read(file).takeUnless { it.contentEquals(publicKey) }?.let { return it }
            } catch (e: IOException) {
                Log.w(TAG, "Still waiting", e)
            }
            delay(POLL_MS)
        }
    }

    /** Not cancellable: halfway, the restore would wait for the next start of the app. */
    private suspend fun takeOver(key: ByteArray): Received = withContext(NonCancellable) {
        try {
            restore.useKey(key)
            Received.DONE
        } catch (e: IOException) {
            Log.w(TAG, "Key not saved", e)
            Received.NOT_SAVED
        } finally {
            requestRestore()
        }
    }

    private suspend fun delete(file: String) = try {
        drive.delete(file)
    } catch (e: IOException) {
        // Already gone, or the next code deletes it.
        Log.w(TAG, "Not deleted", e)
    }

    /** Hands this phone's key to the phone that shows [code]. Only after the user has agreed. */
    suspend fun send(code: PairingCode): Sent = withContext(Dispatchers.IO) {
        try {
            val key = keys.read(checkNotNull(db.stateDao().get()).ownerId) ?: return@withContext Sent.NO_KEY
            val files = drive.list()
            // With them the other phone gets what still waits for this one.
            if (files.none { it.name == BackupCipher(key).keysName(identity.deviceId) }) return@withContext Sent.NOT_IN_BACKUP
            val file = files.find { it.name == code.fileName } ?: return@withContext Sent.NOT_VALID
            val publicKey = drive.read(file.id)
            if (!code.isFor(publicKey)) return@withContext Sent.NOT_VALID
            val reply = Sealing.seal(Base64.getEncoder().encodeToString(publicKey), key, code.purpose)
            drive.write(file.id, file.name, mac = "", reply)
            Sent.DONE
        } catch (e: DriveNotAllowedException) {
            Sent.NOT_ALLOWED
        } catch (e: IOException) {
            Log.w(TAG, "Not sent", e)
            Sent.NO_CONNECTION
        } catch (e: GeneralSecurityException) { // Not a public key, though its hash is in the code.
            Sent.NOT_VALID
        }
    }

    private companion object {
        const val TAG = "KeyTransfer"
        const val POLL_MS = 2_000L
        val VALID_MS = TimeUnit.MINUTES.toMillis(5)
    }
}
