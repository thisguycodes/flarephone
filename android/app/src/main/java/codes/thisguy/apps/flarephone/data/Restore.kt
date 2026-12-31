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
import codes.thisguy.apps.flarephone.backend.BackupKeys
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fills a new database from the backups of all the user's devices, once, and makes this device's own
 * first backup. Meanwhile texts arrive and calls ring, but nothing is confirmed to the backend. Every
 * step can be repeated.
 */
class Restore(
    private val context: Context,
    private val db: AppDatabase,
    private val identity: Identity,
    private val backend: BackendApi,
    private val keys: BackupKeys,
    private val drive: DriveFiles,
    private val backup: Backup,
    private val notifications: AppNotifications,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
) {
    /** False if a later run may do more. */
    suspend fun run(): Boolean = withContext(Dispatchers.IO) {
        val state = db.stateDao().get()
        if (state == null || identity.token.value == null) return@withContext true
        try {
            if (!state.restored) restore(state.ownerId)
            val backedUp = backup.run() != Backup.Result.FAILED
            fetchPictures(state.ownerId)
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

    private suspend fun restore(owner: String) {
        val listed = drive.list()
        val cipher = keys.read(owner)?.let(::BackupCipher)
        if (cipher != null) {
            // The keys first: a sync may read what is adopted at any time.
            val others = listed.mapNotNull { file -> cipher.deviceOfKeys(file.name)?.takeIf { addKeys(cipher, file) } }.distinct() - identity.deviceId
            if (others.isNotEmpty()) backend.adoptQueues(AdoptRequest(others))
        }

        // Listed again: another phone backs up before it confirms, so what is not adopted is in here.
        val files = drive.list()
        var unreadable = files.any { cipher?.owns(it.name) != true }
        val months = mutableListOf<BackedUpMonth>()
        if (cipher != null) {
            for (file in files) {
                if (cipher.deviceOfKeys(file.name) != null) {
                    if (!addKeys(cipher, file)) unreadable = true
                } else if (cipher.isMonth(file.name)) {
                    open<BackedUpMonth>(cipher, file)?.let { months += it } ?: run { unreadable = true }
                }
            }
        }
        db.withTransaction {
            months.forEach { month ->
                month.messages.forEach { merge(it) }
                month.calls.forEach { db.callDao().insertIfNew(it.toRecord()) }
            }
            db.stateDao().setRestored()
        }
        if (unreadable) notifications.showNotice(Notice.OTHER_BACKUP)
        // From the start: status and read marks may have come before their message.
        requestSync()
    }

    private suspend fun addKeys(cipher: BackupCipher, file: DriveFile): Boolean {
        identity.addOlderKeys(open<List<SealingKey>>(cipher, file) ?: return false)
        return true
    }

    /** Null if the file is damaged. */
    private suspend inline fun <reified T> open(cipher: BackupCipher, file: DriveFile): T? {
        val sealed = drive.read(file.id)
        return try {
            BackendJson.decodeFromString<T>(cipher.open(file.name, sealed).decodeToString())
        } catch (e: GeneralSecurityException) {
            damaged(e)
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

    private suspend fun fetchPictures(owner: String) {
        val messages = db.messageDao().withFiles(Place.IN_BACKUP.name).ifEmpty { return }
        val cipher = keys.read(owner)?.let(::BackupCipher)
        val files = drive.list().associateBy { it.name }
        for (message in messages) {
            message.attachments.forEachIndexed { position, attachment ->
                if (attachment.place != Place.IN_BACKUP) return@forEachIndexed
                val name = cipher?.pictureName(message.id, position)
                val content = files[name]?.let { file ->
                    val sealed = drive.read(file.id)
                    try {
                        cipher?.open(file.name, sealed)
                    } catch (e: GeneralSecurityException) {
                        null
                    }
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
