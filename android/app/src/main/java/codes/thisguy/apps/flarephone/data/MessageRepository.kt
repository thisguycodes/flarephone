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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A picked file; readable only while the app runs. */
data class OutgoingAttachment(val uri: Uri, val contentType: String, val fileName: String?)

/**
 * The messages on this device. Everything the backend knows comes in through [QueueStore]; this
 * class adds outgoing messages and marks what has been read. [Sync] tells the backend of both.
 */
class MessageRepository(
    private val context: Context,
    private val vault: Vault,
    phone: PhoneDatabase,
    private val notifications: AppNotifications,
    private val appScope: CoroutineScope,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val outbox = phone.outboxDao()
    private val retrying = Mutex()
    private suspend fun dao() = vault.db().messageDao()

    val conversations: Flow<List<ConversationItem>> = vault.observe { it.messageDao().observeConversations() }

    fun messages(conversationId: String): Flow<List<MessageRecord>> = vault.observe { it.messageDao().observeConversation(conversationId) }

    /** Of these a part may be here already. */
    val missingFiles: Flow<List<MissingFile>> = phone.fileDao().observe()

    /** Queuing outlives the caller: leaving the screen must not drop a message that was sent. */
    suspend fun send(conversationId: String, text: String?, attachments: List<OutgoingAttachment>) =
        appScope.async(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val files = List(attachments.size) { context.mediaFile(id, it) }
            try {
                val copies = attachments.zip(files) { attachment, file ->
                    Attachment(attachment.contentType, attachment.fileName, key = copy(attachment.uri, file))
                }
                val message = MessageRecord(
                    id = id,
                    conversationId = conversationId,
                    direction = MessageDirection.OUTBOUND,
                    from = null,
                    text = text,
                    attachments = copies,
                    status = MessageStatus.QUEUED,
                    sentAt = clock(),
                    attempt = 1,
                )
                // In this order: if it breaks off in between, the text is sent and comes back from the backend.
                outbox.put(message.toOutgoing())
                dao().upsert(message)
            } catch (e: Throwable) {
                outbox.delete(id, attempt = 1)
                files.forEach { it.delete() }
                throw e
            }
            requestSync()
        }.await()

    /** Sends a failed message again. One at a time: a second tap must find it queued, and not touch its row in the outbox. */
    suspend fun retry(messageId: String): Unit = retrying.withLock {
        val now = clock()
        val failed = dao().byIds(listOf(messageId)).single()
        if (failed.status != MessageStatus.FAILED) return
        val message = failed.copy(attempt = failed.attempt + 1, sentAt = now).toOutgoing()
        outbox.put(message)
        // The backend may have told just now that it was sent after all.
        if (dao().queueAgain(messageId, now) == 0) outbox.delete(messageId, message.attempt)
        requestSync()
    }

    suspend fun markRead(conversationId: String) {
        val marked = dao().markRead(conversationId)
        notifications.cancelMessage(conversationId)
        if (marked > 0) requestSync()
    }

    /** Returns its key. The picker's grant ends with the app, and the user may delete the picture before it is sent. */
    private fun copy(uri: Uri, target: File): String {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
        return input.use { it.encryptTo(target) }
    }
}
