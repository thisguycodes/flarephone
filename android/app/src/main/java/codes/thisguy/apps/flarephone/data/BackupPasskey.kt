package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Passkeys
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Names the files in Drive that hold the key of a backup, sealed with the secret of a passkey. */
object PasskeyFile {
    private const val PREFIX = "passkey."

    fun name(keyId: String, passkeyId: String) = "$PREFIX$keyId.$passkeyId"
    fun isFile(name: String) = name.startsWith(PREFIX)
    fun isFor(name: String, keyId: String) = name.startsWith("$PREFIX$keyId.")

    /** Base64url has no dot. */
    fun passkeyOf(name: String) = name.substringAfterLast('.')
}

/** Drive has nothing that a passkey could open. */
class NoOtherBackupException : IOException()

enum class PasskeyTask {
    /** Whatever this phone needs for its backup. */
    PROTECT,

    /** Gets the key of a backup that is not the one of this phone. */
    OPEN_OTHER,

    /** Makes a new key. What no key here opens stays locked in Drive. */
    START_OVER,
}

/** Makes sure that the user can get the key of the backup back with a passkey, or gets it back. */
class BackupPasskey(
    private val db: AppDatabase,
    private val identity: Identity,
    private val drive: DriveFiles,
    private val passkeys: Passkeys,
    private val backup: Backup,
    private val restore: Restore,
    /** Runs [Restore]. */
    private val requestRestore: () -> Unit,
) {
    /**
     * To [PasskeyTask.PROTECT] with a key here, sees to it that there is a passkey for it, unless another key has
     * replaced it. Without one, gets the key from Drive with a passkey, or makes a new one if Drive has none.
     * Throws [IOException], among them [codes.thisguy.apps.flarephone.backend.PasskeyException],
     * [NoOtherBackupException] and [codes.thisguy.apps.flarephone.backend.DriveNotAllowedException], or
     * [GeneralSecurityException] if what is in Drive does not open.
     */
    suspend fun protect(activity: Context, task: PasskeyTask = PasskeyTask.PROTECT) = withContext(Dispatchers.IO) {
        try {
            val files = drive.list()
            val own = identity.backupKey
            val cipher = own?.let(::BackupCipher)
            val (ownFiles, otherFiles) = files.filter { PasskeyFile.isFile(it.name) }
                .partition { cipher != null && PasskeyFile.isFor(it.name, cipher.id) }
            if (task == PasskeyTask.START_OVER || (task == PasskeyTask.PROTECT && own == null && otherFiles.isEmpty())) {
                val key = ByteArray(BackupCipher.KEY_BYTES).also(SecureRandom()::nextBytes)
                addPasskey(activity, key)
                use(key)
            } else if (task == PasskeyTask.OPEN_OTHER || own == null) {
                use(unlock(activity, otherFiles))
            } else if (ownFiles.isEmpty() && files.none { cipher!!.isReplacedBy(it.name) }) {
                addPasskey(activity, own)
            }
            requestRestore()
        } finally {
            backup.check()
        }
    }

    /** Asks for the passkey and tells whether it still opens the key of this phone. */
    suspend fun opens(activity: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val own = identity.backupKey ?: return@withContext false
            val id = BackupCipher(own).id
            unlock(activity, drive.list().filter { PasskeyFile.isFor(it.name, id) }).contentEquals(own)
        } catch (e: IOException) {
            Log.w(TAG, "Not opened", e)
            false
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "Not opened", e)
            false
        }
    }

    private suspend fun use(key: ByteArray) = withContext(NonCancellable) { restore.useKey(key) }

    /** Always asks the new passkey for its secret, too: not every provider has one, and few tell when creating it. */
    private suspend fun addPasskey(activity: Context, key: ByteArray) {
        // The password manager shows the name. Without the time, two passkeys would look the same.
        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT))
        val id = passkeys.create(activity, userName = "${checkNotNull(db.stateDao().get()).email} ($time)")
        val passkey = passkeys.secret(activity, listOf(id))
        val name = PasskeyFile.name(BackupCipher(key).id, passkey.id)
        drive.write(null, name, mac = "", BackupCipher(passkey.secret).seal(name, key))
    }

    private suspend fun unlock(activity: Context, files: List<DriveFile>): ByteArray {
        if (files.isEmpty()) throw NoOtherBackupException()
        val passkey = passkeys.secret(activity, files.map { PasskeyFile.passkeyOf(it.name) }.distinct())
        val file = files.find { PasskeyFile.passkeyOf(it.name) == passkey.id } ?: throw GeneralSecurityException("not one of the passkeys")
        val key = BackupCipher(passkey.secret).open(file.name, drive.read(file.id))
        if (key.size != BackupCipher.KEY_BYTES) throw GeneralSecurityException("not a key")
        return key
    }

    private companion object {
        const val TAG = "BackupPasskey"
    }
}
