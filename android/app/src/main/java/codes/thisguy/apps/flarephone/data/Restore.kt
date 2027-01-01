package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.AdoptRequest
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Fills a new database from the backups of all the user's devices, once, and makes this device's own
 * first backup. Meanwhile texts arrive and calls ring, but nothing is confirmed to the backend. Every
 * step can be repeated. It waits until this phone has a key; each new one starts it once more.
 */
class Restore(
    private val context: Context,
    private val db: AppDatabase,
    private val identity: Identity,
    private val backend: BackendApi,
    private val drive: DriveFiles,
    private val backup: Backup,
    private val notifications: AppNotifications,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
) {
    private val lock = Mutex()

    /** False if a later run may do more. */
    suspend fun run(): Boolean = withContext(Dispatchers.IO) {
        if (db.stateDao().get() == null || identity.token.value == null) return@withContext true
        try {
            if (identity.backupKey == null) {
                // Getting one starts this again.
                backup.check()
                return@withContext true
            }
            lock.withLock { if (db.stateDao().get()?.restored == false) restore() }
            val backedUp = backup.run() != Backup.Result.FAILED
            fetchPictures()
            backedUp
        } catch (e: DriveNotAllowedException) {
            // Allowing it starts this again.
            backup.check()
            true
        } catch (e: IOException) {
            Log.w(TAG, "Not restored yet", e)
            false
        } catch (e: BackendException) {
            Log.w(TAG, "Not restored yet", e)
            false
        }
    }

    /**
     * From now on [key] is the key of this phone. The key until now goes into Drive, sealed with it, so that
     * every phone with [key] can read both sets. Then [run] has to follow, also after an [IOException].
     */
    suspend fun useKey(key: ByteArray) = lock.withLock {
        backup.pausedFor {
            val old = identity.backupKey
            if (key.contentEquals(old)) return@pausedFor
            if (old != null) {
                // This phone reads all of it already. Going back would make each key the older one of the other.
                if (ciphers(drive.list()).any { it.id == BackupCipher(key).id }) return@pausedFor
                val cipher = BackupCipher(key)
                val name = cipher.olderKeyName(BackupCipher(old))
                drive.write(null, name, cipher.mac(name, old), cipher.seal(name, old))
            }
            // Before the new key is saved: stopped in between, the restore would never come.
            db.stateDao().setNotRestored()
            identity.backupKey = key
            notifications.cancelNotice(Notice.OTHER_BACKUP)
        }
    }

    private suspend fun restore() {
        // The keys first: a sync may read what is adopted at any time.
        val others = list()
            .mapNotNull { (file, cipher) -> cipher?.deviceOfKeys(file.name)?.takeIf { addKeys(cipher, file) } }
            .distinct() - identity.deviceId
        if (others.isNotEmpty()) backend.adoptQueues(AdoptRequest(others))

        // Listed again: another phone backs up before it confirms, so what is not adopted is in here.
        var unreadable = false
        val months = mutableListOf<BackedUpMonth>()
        for ((file, cipher) in list()) {
            if (cipher == null) {
                unreadable = true
            } else if (cipher.deviceOfKeys(file.name) != null) {
                if (!addKeys(cipher, file)) unreadable = true
            } else if (cipher.isMonth(file.name)) {
                open<BackedUpMonth>(cipher, file)?.let { months += it } ?: run { unreadable = true }
            }
        }
        db.withTransaction {
            months.forEach { month ->
                month.messages.forEach { merge(it) }
                month.calls.forEach {
                    db.callDao().insertStart(it.toStart())
                    it.toEnd()?.let { end -> db.callDao().insertEnd(end) }
                }
            }
            db.stateDao().setRestored()
        }
        if (unreadable) notifications.showNotice(Notice.OTHER_BACKUP)
        // From the start: status and read marks may have come before their message.
        requestSync()
    }

    /** The files of all backups, each with the cipher it belongs to, or null if its key is not known here. */
    private suspend fun list(): List<Pair<DriveFile, BackupCipher?>> {
        val files = drive.list().filterNot { PairingCode.isFile(it.name) || PasskeyFile.isFile(it.name) }
        val ciphers = ciphers(files)
        return files.map { file -> file to ciphers.find { it.owns(file.name) } }
    }

    /** Of the key of this phone and of all older ones that it leads to. */
    private suspend fun ciphers(files: List<DriveFile>): List<BackupCipher> {
        val ciphers = listOfNotNull(identity.backupKey?.let(::BackupCipher)).toMutableList()
        var next = 0
        while (next < ciphers.size) {
            val cipher = ciphers[next++]
            for (file in files.filter { cipher.idOfOlderKey(it.name) != null }) {
                val older = BackupCipher(read(cipher, file) ?: continue)
                if (ciphers.none { it.id == older.id }) ciphers += older
            }
        }
        return ciphers
    }

    private suspend fun addKeys(cipher: BackupCipher, file: DriveFile): Boolean {
        identity.addOlderKeys(open<List<SealingKey>>(cipher, file) ?: return false)
        return true
    }

    /** Null if the file is damaged. */
    private suspend fun read(cipher: BackupCipher, file: DriveFile): ByteArray? {
        val sealed = drive.read(file.id)
        return try {
            cipher.open(file.name, sealed)
        } catch (e: GeneralSecurityException) {
            damaged(e)
        }
    }

    /** Null if the file is damaged. */
    private suspend inline fun <reified T> open(cipher: BackupCipher, file: DriveFile): T? = read(cipher, file)?.let {
        try {
            BackendJson.decodeFromString<T>(it.decodeToString())
        } catch (e: IllegalArgumentException) { // Not the expected JSON.
            damaged(e)
        }
    }

    private fun damaged(e: Exception): Nothing? {
        // The message of the exception can quote the content.
        Log.w(TAG, "Backup file not readable: ${e.javaClass.simpleName}")
        return null
    }

    private suspend fun merge(backedUp: BackedUpMessage) {
        val message = backedUp.message
        val known = db.messageDao().byIds(listOf(message.id)).firstOrNull()?.advancedTo(message.attempt, message.status, message.sentAt)
        val merged = when {
            known == null -> message.toRecord(Place.IN_BACKUP, entry = null, if (backedUp.read) ReadState.READ else ReadState.UNREAD)
            backedUp.read && known.read == ReadState.UNREAD -> known.copy(read = ReadState.READ)
            else -> known
        }
        db.messageDao().upsert(merged)
    }

    private suspend fun fetchPictures() {
        val messages = db.messageDao().withFiles(Place.IN_BACKUP.name).ifEmpty { return }
        val files = list().associateBy { (file) -> file.name }
        val ciphers = files.values.mapNotNull { (_, cipher) -> cipher }.distinct()
        for (message in messages) {
            message.attachments.forEachIndexed { position, attachment ->
                if (attachment.place != Place.IN_BACKUP) return@forEachIndexed
                val content = ciphers.firstNotNullOfOrNull { cipher ->
                    files[cipher.pictureName(message.id, position)]?.let { (file) -> read(cipher, file) }
                }
                content?.let { context.messageFile(message.id, position).writeBytes(it) }
                db.messageDao().setPlace(message.id, position, if (content == null) Place.GONE else Place.HERE, from = Place.IN_BACKUP)
            }
        }
    }

    companion object {
        private const val TAG = "Restore"

        /** Whether there is something to fetch from the backup. */
        suspend fun isDue(db: AppDatabase): Boolean {
            val state = db.stateDao().get() ?: return false
            return !state.restored || db.messageDao().withFiles(Place.IN_BACKUP.name).isNotEmpty()
        }
    }
}

private fun CallInfo.toStart() =
    CallStart(callId, telecomId = null, lineId, direction, if (direction == CallDirection.INBOUND) from else to, startedAt)

private fun CallInfo.toEnd() = endedAt?.let { CallEnd(callId, answeredAt, it, endReason ?: CallEndReason.UNKNOWN) }
