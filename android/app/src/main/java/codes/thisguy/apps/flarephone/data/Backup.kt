package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.BackupKeys
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.ConfirmRequest
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Why messages are not backed up; the user can do something about it. */
sealed interface BackupProblem {
    data object NoScreenLock : BackupProblem
    data object DriveNotAllowed : BackupProblem

    /** Nothing but time has shown it. */
    data class Overdue(val since: Long) : BackupProblem
}

/**
 * Keeps an encrypted copy of the database in the user's Drive, then tells the backend that it may
 * delete what is in there. What has to be uploaded is found by comparing, so whatever went wrong
 * before is repaired by the next run.
 */
class Backup(
    private val context: Context,
    private val db: AppDatabase,
    private val identity: Identity,
    private val backend: BackendApi,
    private val keys: BackupKeys,
    private val drive: DriveFiles,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Result { COMPLETE, OBSTACLE, FAILED }

    private val lock = Mutex()

    private val _problem = MutableStateFlow<BackupProblem?>(null)
    val problem: StateFlow<BackupProblem?> = _problem.asStateFlow()

    /** COMPLETE if everything here is in the backup. OBSTACLE: see [problem]. */
    suspend fun run(): Result = lock.withLock {
        val result = withContext(Dispatchers.IO) {
            try {
                backUp()
            } catch (e: DriveNotAllowedException) {
                Result.OBSTACLE
            } catch (e: IOException) {
                Log.w(TAG, "Backup failed", e)
                Result.FAILED
            }
        }
        check()
        result
    }

    /** Runs [block] while there is no backup in progress. */
    suspend fun <T> pausedFor(block: suspend () -> T): T = lock.withLock { block() }

    /**
     * Looks for a [problem] without backing up. True if that should follow at once: what was missing is
     * there again, or the screen lock is gone, and then [run] takes the key out of the cloud.
     */
    suspend fun check(): Boolean {
        val state = db.stateDao().get() ?: return false
        val before = _problem.value
        val now = when {
            !attempt(true) { keys.endToEnd() } -> BackupProblem.NoScreenLock
            // Without a network the last answer counts.
            !attempt(_problem.value != BackupProblem.DriveNotAllowed) { drive.permission(state.email) == null } -> BackupProblem.DriveNotAllowed
            clock() - state.lastBackup > OVERDUE_MS -> BackupProblem.Overdue(state.lastBackup)
            else -> null
        }
        _problem.value = now
        val repaired = before == BackupProblem.NoScreenLock || before == BackupProblem.DriveNotAllowed
        return now != before && (repaired || now == BackupProblem.NoScreenLock)
    }

    private suspend fun attempt(otherwise: Boolean, question: suspend () -> Boolean) = try {
        question()
    } catch (e: IOException) {
        Log.w(TAG, "Not known", e)
        otherwise
    }

    private suspend fun backUp(): Result {
        val state = db.stateDao().get()
        // Before that, a month file of this device may hold more than the database.
        if (state == null || !state.restored) return Result.FAILED
        val known = keys.read(state.ownerId)
        if (!keys.endToEnd()) {
            known?.let { keys.save(state.ownerId, it, cloud = false) }
            return Result.OBSTACLE
        }
        val key = known ?: ByteArray(BackupCipher.KEY_BYTES).also(SecureRandom()::nextBytes)
        // Also a known one: it may not be in the cloud yet.
        keys.save(state.ownerId, key, cloud = true)
        val cipher = BackupCipher(key)

        val messages = db.messageDao().all()
        val calls = db.callDao().all()
        val folder = Folder(cipher, drive.list())
        folder.putKeys()
        BackedUpMonth.split(messages.map { it.toBackup() }, calls.map { it.toInfo() }).forEach { (month, content) ->
            folder.put(cipher.monthName(identity.deviceId, month), BackendJson.encodeToString(content).toByteArray())
        }
        messages.forEach { message ->
            message.attachments.forEachIndexed { position, attachment ->
                val file = context.messageFile(message.id, position)
                val name = cipher.pictureName(message.id, position)
                if (attachment.place == Place.HERE && file.isFile && name !in folder) folder.put(name, file.readBytes())
            }
        }
        db.stateDao().setLastBackup(clock())
        identity.activateNewestKey()

        // The backend is to keep a file until it is in the backup.
        val firstMissing = messages.flatMap { it.attachments }.filter { it.place == Place.AT_SERVER }.mapNotNull { it.entry }.minOrNull()
        try {
            confirm(minOf(state.last, (firstMissing ?: Long.MAX_VALUE) - 1), state.last, cipher)
        } catch (e: BackendException) {
            // The backup is complete all the same, and the next run confirms it.
            Log.w(TAG, "Not confirmed", e)
        }
        return Result.COMPLETE
    }

    private suspend fun confirm(number: Long, last: Long, cipher: BackupCipher) {
        val reply = backend.confirmQueue(ConfirmRequest(number, identity.publicKey))
        db.stateDao().setConfirmed(number)
        if (!reply.rotate || number < last) return
        // What waits there may still need one of the keys that are dropped now.
        if (backend.readQueue(QueueRequest(last, identity.publicKey, identity.installationId)).entries.isNotEmpty()) return
        identity.rotateKeys()
        Folder(cipher, drive.list()).putKeys()
        identity.activateNewestKey()
        backend.confirmQueue(ConfirmRequest(number, identity.publicKey))
    }

    private inner class Folder(private val cipher: BackupCipher, files: List<DriveFile>) {
        private val newest = files.groupBy { it.name }.mapValues { (_, same) -> same.maxBy { it.modifiedTime } }

        operator fun contains(name: String) = name in newest

        /** Uploads [content] if it is not there yet. */
        suspend fun put(name: String, content: ByteArray) {
            val file = newest[name]
            val mac = cipher.mac(name, content)
            if (file?.mac != mac) drive.write(file?.id, name, mac, cipher.seal(name, content))
        }

        suspend fun putKeys() = put(cipher.keysName(identity.deviceId), BackendJson.encodeToString(identity.keys).toByteArray())
    }

    companion object {
        private const val TAG = "Backup"
        private val OVERDUE_MS = TimeUnit.DAYS.toMillis(4)
        private val DAY_MS = TimeUnit.DAYS.toMillis(1)

        /** Whether [state] has something that is not in the backup, as far as can be told without looking. */
        fun isDue(state: AppState, now: Long = System.currentTimeMillis()) =
            state.restored && (state.last > state.confirmed || now - state.lastBackup > DAY_MS)
    }
}

/**
 * A text that is still to be sent is "not sent" in the backup, in the attempt before: a restored one is not
 * sent by itself, and what the backend says about the real sending wins.
 */
private fun MessageRecord.toBackup(): BackedUpMessage {
    val queued = status == MessageStatus.QUEUED
    val conversation = Conversation.parse(conversationId)
    val message = Message(
        id, conversation.lineId, direction, from.orEmpty(), conversation.participants, text,
        media = attachments.map { MediaRef(it.contentType, it.fileName) },
        status = if (queued) MessageStatus.FAILED else status,
        sentAt = sentAt,
        attempt = if (queued) attempt - 1 else attempt,
    )
    return BackedUpMessage(message, read = read != ReadState.UNREAD)
}

/** The own number is not known any more, and nothing shows it. */
private fun CallRecord.toInfo() = CallInfo(
    callId, direction, lineId,
    from = if (direction == CallDirection.INBOUND) remoteNumber else "",
    to = if (direction == CallDirection.INBOUND) "" else remoteNumber,
    endReason, startedAt, answeredAt, endedAt,
)
