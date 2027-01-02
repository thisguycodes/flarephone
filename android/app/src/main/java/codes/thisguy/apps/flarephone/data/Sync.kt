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
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.security.GeneralSecurityException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads the queue, sends what is waiting here, fetches files, and has the backend delete what is then safely here. The queue
 * comes first, so that news does not wait for an upload.
 */
class Sync(
    private val context: Context,
    db: AppDatabase,
    private val backend: BackendApi,
    private val identity: Identity,
    private val tokens: TokenRenewal,
    private val queue: QueueStore,
    /** Everything at the backend is known here. */
    private val upToDate: () -> Unit,
) {
    private val messages = db.messageDao()
    private val state = db.stateDao()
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
            val page = backend.readQueue(QueueRequest(after, identity.publicKey, identity.installationId))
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
        for (message in messages.queued()) {
            if (message.conversationId in heldBack) continue
            val files = message.attachments.mapIndexed { position, it ->
                MessageFile(context.messageFile(message.id, position), it.contentType, it.fileName)
            }
            if (message.attachments.any { it.place == Place.AT_SERVER }) {
                // A message of another phone, whose files are not here yet.
                heldBack += message.conversationId
            } else if (files.any { !it.file.isFile }) {
                messages.settle(message.id, message.attempt, MessageStatus.FAILED)
            } else {
                val to = Conversation.parse(message.conversationId)
                val request = SendMessageRequest(to.lineId, to.participants, message.text, message.attempt)
                try {
                    accept(backend.sendMessage(message.id, request, files))
                    messages.settle(message.id, message.attempt, MessageStatus.SENT)
                } catch (e: BackendException) {
                    if (e.isTransient) {
                        heldBack += message.conversationId
                    } else {
                        messages.settle(message.id, message.attempt, MessageStatus.FAILED)
                    }
                }
            }
        }
        return heldBack.isEmpty()
    }

    private suspend fun reportRead() {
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
        for (message in messages.withFiles(Place.AT_SERVER.name)) {
            message.attachments.forEachIndexed { position, attachment ->
                if (attachment.place != Place.AT_SERVER) return@forEachIndexed
                val number = checkNotNull(attachment.entry)
                complete = attempt { messages.setPlace(message.id, position, fetch(number, message.id, position), from = Place.AT_SERVER) } && complete
            }
        }
        return complete
    }

    private suspend fun fetch(number: Long, messageId: String, position: Int): Place = try {
        val file = backend.downloadFile(number, position)
        val content = identity.key(file.keyId)?.open(file.bytes, Sealing.FILE, Sealing.fileContext(messageId, position))
        if (content != null) {
            context.messageFile(messageId, position).outputStream().use {
                it.write(content)
                // The backend deletes its copy next.
                it.fd.sync()
            }
        }
        if (content == null) Place.GONE else Place.HERE
    } catch (e: GeneralSecurityException) {
        Place.GONE
    } catch (e: BackendException) {
        if (e.httpStatus != 404) throw e
        Place.GONE
    }

    private suspend fun confirm() {
        val known = state.get() ?: return
        if (known.historyExpected) return
        // The backend is to keep a file until it has been fetched.
        val missing = messages.withFiles(Place.AT_SERVER.name).flatMap { it.attachments }.filter { it.place == Place.AT_SERVER }
        val number = minOf(known.last, (missing.mapNotNull { it.entry }.minOrNull() ?: Long.MAX_VALUE) - 1)
        if (number <= known.confirmed) return
        val reply = backend.confirmQueue(ConfirmRequest(number, identity.publicKey))
        state.setConfirmed(number)
        if (!reply.rotate || number < known.last) return
        // What waits there may still need the key that is dropped now.
        if (backend.readQueue(QueueRequest(number, identity.publicKey, identity.installationId)).entries.isNotEmpty()) return
        identity.rotateKeys()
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
