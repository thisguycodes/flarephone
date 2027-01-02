package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.ConfirmRequest
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MessageFile
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.backend.ReadRequest
import codes.thisguy.apps.flarephone.backend.Receipt
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.isTransient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads the queue, sends what is waiting here, fetches files, and has the backend delete what is then safely here. The queue
 * comes first, so that news does not wait for an upload. While the phone is locked it does the same, but for read marks and new
 * keys.
 */
class Sync(
    private val context: Context,
    private val phone: PhoneDatabase,
    private val vault: Vault,
    private val backend: BackendApi,
    private val identity: Identity,
    private val tokens: TokenRenewal,
    private val queue: QueueStore,
    /** Everything at the backend is known here. */
    private val upToDate: () -> Unit,
) {
    private val state = phone.stateDao()
    private val reading = Mutex()
    private val transferring = Mutex()

    /** A reply has shown that entries are missing here. */
    @Volatile
    private var gap = false

    /** False if something is left to do that a later run may manage. Runs may overlap. */
    suspend fun run(): Boolean {
        if (identity.token.value == null) return true
        var read: Boolean
        var transferred: Boolean
        do {
            // One that is cancelled leaves the gap to the run that replaces it.
            currentCoroutineContext().ensureActive()
            gap = false
            read = attempt { read() }
            // A caller that is cancelled does not stop it: every request restarts the job, and an upload
            // that had to start again each time might never finish.
            transferred = transferring.withLock { withContext(NonCancellable) { transfer() } }
        } while (gap)
        return read && transferred
    }

    private suspend fun read(): Unit = reading.withLock {
        var renew: Boolean
        do {
            val after = state.get()?.last ?: return
            val page = backend.readQueue(QueueRequest(after, identity.publicKey, identity.contentKey, identity.installationId))
            queue.store(page.entries, after)
            renew = page.renew
        } while (page.more)
        upToDate()
        if (renew) tokens.renew()
    }

    private suspend fun transfer(): Boolean {
        val sent = sendQueued()
        val reported = attempt { reportRead() }
        val fetched = fetchFiles()
        return attempt { confirm() } && fetched && sent && reported
    }

    /**
     * Sends what is queued, oldest first. A temporary failure holds back the rest of that
     * conversation, so that its messages stay in order.
     */
    private suspend fun sendQueued(): Boolean {
        val heldBack = mutableSetOf<String>()
        val missing = phone.fileDao().all().map { it.messageId }.toSet()
        // The backend knows an id for 30 days: after that it could send a text twice that another phone has sent, too.
        val tooOld = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)
        for (message in phone.outboxDao().all()) {
            if (message.conversationId in heldBack) continue
            if (message.messageId in missing) {
                // A message of another phone, whose files are not here yet.
                heldBack += message.conversationId
                continue
            }
            val stored = message.attachments.mapIndexed { position, it -> it to context.mediaFile(message.messageId, position) }
            if (message.sentAt < tooOld || stored.any { (attachment, file) -> attachment.key == null || !file.isFile }) {
                queue.finish(message, MessageStatus.FAILED)
                continue
            }
            val files = stored.map { (attachment, file) -> MessageFile(file, attachment.key!!, attachment.contentType, attachment.fileName) }
            val to = Conversation.parse(message.conversationId)
            val request = SendMessageRequest(to.lineId, to.participants, message.text, message.attempt)
            try {
                accept(backend.sendMessage(message.messageId, request, files))
                queue.finish(message, MessageStatus.SENT)
            } catch (e: BackendException) {
                if (e.isTransient) heldBack += message.conversationId else queue.finish(message, MessageStatus.FAILED)
            }
        }
        return heldBack.isEmpty()
    }

    private suspend fun reportRead() {
        // Nothing is read while the phone is locked.
        val messages = vault.open()?.messageDao() ?: return
        while (true) {
            val ids = messages.readHere(READ_BATCH).ifEmpty { return }
            accept(backend.markRead(ReadRequest(ids)))
            messages.setRead(ids)
        }
    }

    private suspend fun accept(receipt: Receipt) {
        if (receipt.entry?.let { queue.accept(it) } == false) gap = true
    }

    private suspend fun fetchFiles(): Boolean {
        var complete = true
        for (file in phone.fileDao().all()) complete = attempt { fetch(file) } && complete
        return complete
    }

    /** It is stored as it comes. Its key is in the message, which may still be sealed. */
    private suspend fun fetch(missing: MissingFile) {
        val file = context.mediaFile(missing.messageId, missing.position)
        try {
            file.outputStream().use {
                backend.downloadFile(missing.entry, missing.position, it)
                // The backend deletes its copy next.
                it.fd.sync()
            }
        } catch (e: BackendException) {
            if (e.httpStatus != 404) throw e
            file.delete()
        }
        phone.fileDao().delete(missing.messageId, missing.position, missing.entry)
    }

    private suspend fun confirm() {
        val known = state.get() ?: return
        if (known.historyExpected) return
        // The backend is to keep a file until it has been fetched.
        val number = minOf(known.last, (phone.fileDao().all().minOfOrNull { it.entry } ?: Long.MAX_VALUE) - 1)
        if (number <= known.confirmed) return
        val reply = backend.confirmQueue(ConfirmRequest(number, identity.publicKey, identity.contentKey))
        state.setConfirmed(number)
        if (!reply.rotate || number < known.last) return
        // While the phone is locked, nothing can be stored with the messages. The backend asks again.
        val db = vault.open() ?: return
        // What waits here or there may still need the keys that are dropped now.
        queue.settle()
        if (phone.waitingDao().all().any { it.content != null }) return
        val request = QueueRequest(number, identity.publicKey, identity.contentKey, identity.installationId)
        if (backend.readQueue(request).entries.isNotEmpty()) return
        identity.rotateKeys(contentKey = db.contentKeyDao().next(identity.contentKey))
        // That tells the backend: another phone looks the key up there.
        gap = true
    }

    /** False if [step] failed and may work later. */
    private suspend fun attempt(step: suspend () -> Unit): Boolean = try {
        step()
        true
    } catch (e: BackendException) {
        Log.w("Sync", "A step failed", e)
        !e.isTransient
    }

    private companion object {
        /** As many as one request may have. */
        const val READ_BATCH = 200
    }
}
