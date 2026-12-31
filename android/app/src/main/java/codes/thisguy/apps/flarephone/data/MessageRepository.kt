package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.net.Uri
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow

/** A picked file; readable only while the app runs. */
data class OutgoingAttachment(val uri: Uri, val contentType: String, val fileName: String?)

/**
 * The messages on this device. Everything the backend knows comes in through [QueueStore]; this
 * class adds outgoing messages and marks what has been read. [Sync] tells the backend of both.
 */
class MessageRepository(
    private val context: Context,
    db: AppDatabase,
    private val notifications: AppNotifications,
    private val appScope: CoroutineScope,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.messageDao()

    val conversations: Flow<List<ConversationItem>> = dao.observeConversations()

    fun messages(conversationId: String): Flow<List<MessageRecord>> = dao.observeConversation(conversationId)

    /** Queuing outlives the caller: leaving the screen must not drop a message that was sent. */
    suspend fun send(conversationId: String, text: String?, attachments: List<OutgoingAttachment>) =
        appScope.async(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val files = List(attachments.size) { context.messageFile(id, it) }
            try {
                attachments.zip(files) { attachment, file -> copy(attachment.uri, file) }
                val message = MessageRecord(
                    id = id,
                    conversationId = conversationId,
                    direction = MessageDirection.OUTBOUND,
                    from = null,
                    text = text,
                    attachments = attachments.map { Attachment(it.contentType, it.fileName, Attachment.Place.HERE) },
                    status = MessageStatus.QUEUED,
                    sentAt = clock(),
                    attempt = 1,
                )
                dao.upsert(message)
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

    suspend fun markRead(conversationId: String) {
        val marked = dao.markRead(conversationId)
        notifications.cancelMessage(conversationId)
        if (marked > 0) requestSync()
    }

    /** The picker's grant ends with the app, and the user may delete the picture before it is sent. */
    private fun copy(uri: Uri, target: File) {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
        input.use { source -> target.outputStream().use { source.copyTo(it) } }
    }
}
