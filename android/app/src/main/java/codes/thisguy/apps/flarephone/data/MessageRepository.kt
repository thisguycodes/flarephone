package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.net.Uri
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageFile
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.isTransient
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A picked file; readable only while the app runs. */
data class OutgoingAttachment(val uri: Uri, val contentType: String, val fileName: String?)

/**
 * The messages on this device. Everything the backend knows comes in through [ChangeSync]; this
 * class adds outgoing messages, sends them, and keeps what has been read.
 */
class MessageRepository(
    private val context: Context,
    db: AppDatabase,
    private val backend: BackendApi,
    private val notifications: AppNotifications,
    private val appScope: CoroutineScope,
    /** Reads the change feed and runs [sendQueued]. */
    private val requestSync: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.messageDao()
    private val sending = Mutex()

    val conversations: Flow<List<ConversationItem>> = dao.observeConversations()

    fun messages(conversationId: String): Flow<List<MessageRecord>> = dao.observeConversation(conversationId)

    /** Queuing outlives the caller: leaving the screen must not drop a message that was sent. */
    suspend fun send(conversationId: String, text: String?, attachments: List<OutgoingAttachment>) =
        appScope.async(Dispatchers.IO) {
            val files = mutableListOf<File>()
            try {
                attachments.forEach { copy(it.uri, newFile().also(files::add)) }
                val message = MessageRecord(
                    id = UUID.randomUUID().toString(),
                    conversationId = conversationId,
                    direction = MessageDirection.OUTBOUND,
                    from = null,
                    text = text,
                    attachments = attachments.zip(files) { it, file ->
                        Attachment(it.contentType, it.fileName, localPath = file.path)
                    },
                    status = MessageStatus.QUEUED,
                    sentAt = clock(),
                )
                dao.upsert(listOf(message))
            } catch (e: Throwable) {
                files.forEach { it.delete() }
                throw e
            }
            requestSync()
        }.await()

    /** Sends a failed message again. */
    suspend fun retry(messageId: String) {
        dao.queueAgain(messageId, clock())
        requestSync()
    }

    /**
     * Sends what is queued, oldest first. A temporary failure holds back the rest of that
     * conversation, so that its messages stay in order. False if something is left.
     *
     * Concurrent calls run one after the other. A caller that is cancelled does not stop the sending:
     * every push restarts the job, and an upload that had to start again each time might never finish.
     */
    suspend fun sendQueued(): Boolean = sending.withLock { withContext(NonCancellable) { sendAll() } }

    private suspend fun sendAll(): Boolean {
        val heldBack = mutableSetOf<String>()
        for (message in dao.queued()) {
            if (message.conversationId in heldBack) continue
            try {
                dao.settle(message.id, if (send(message)) MessageStatus.SENT else MessageStatus.FAILED)
            } catch (e: BackendException) {
                if (e.isTransient) heldBack += message.conversationId else dao.settle(message.id, MessageStatus.FAILED)
            }
        }
        return heldBack.isEmpty()
    }

    /** False if a file is gone. An attachment without one is at the backend: the message has failed there. */
    private suspend fun send(message: MessageRecord): Boolean {
        val files = message.attachments.mapNotNull { attachment ->
            attachment.localPath?.let { MessageFile(File(it), attachment.contentType, attachment.fileName) }
        }
        if (files.any { !it.file.isFile }) return false
        val to = Conversation.parse(message.conversationId)
        backend.sendMessage(message.id, SendMessageRequest(to.lineId, to.participants, message.text), files)
        return true
    }

    suspend fun markRead(conversationId: String) {
        dao.markRead(conversationId)
        notifications.cancelMessage(conversationId)
    }

    private fun newFile() = File(File(context.filesDir, "outgoing").apply { mkdirs() }, UUID.randomUUID().toString())

    /** The picker's grant ends with the app, and the user may delete the picture before it is sent. */
    private fun copy(uri: Uri, target: File) {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
        input.use { source -> target.outputStream().use { source.copyTo(it) } }
    }
}
