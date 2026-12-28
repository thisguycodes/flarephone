package codes.thisguy.apps.flarephone.messaging

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.AttachmentEntity
import codes.thisguy.apps.flarephone.data.AttachmentItem
import codes.thisguy.apps.flarephone.data.ConversationEntity
import codes.thisguy.apps.flarephone.data.ConversationItem
import codes.thisguy.apps.flarephone.data.ConversationSummary
import codes.thisguy.apps.flarephone.data.MessageEntity
import codes.thisguy.apps.flarephone.data.MessageItem
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.MessageWithAttachments
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.snippetOf
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Result of one delivery attempt. A rejected message is DONE, so that it does not block the ones behind it. */
enum class SendOutcome { DONE, RETRY }

/**
 * Room-backed message store. Everything the backend knows comes in through the change feed
 * ([requestSync]); this class only adds outgoing messages and local read state.
 */
class DefaultMessageRepository(
    context: Context,
    private val db: AppDatabase,
    private val backend: BackendApi,
    private val session: SessionRepository,
    private val notifications: AppNotifications,
    private val appScope: CoroutineScope,
    private val requestSync: () -> Unit,
    private val scheduler: SendScheduler = WorkManagerSendScheduler(context),
    private val clock: () -> Long = System::currentTimeMillis,
) : MessageRepository {

    private val context = context.applicationContext
    private val conversationDao = db.conversationDao()
    private val messageDao = db.messageDao()
    private val downloadLocks = ConcurrentHashMap<String, Mutex>()

    override val conversations: Flow<List<ConversationItem>> =
        conversationDao.observeSummaries().map { rows -> rows.map { it.toItem() } }

    // A thread that was just started has no message and is not in [conversations] yet, but its
    // screen needs the recipient and the line.
    override fun conversation(conversationId: String): Flow<ConversationItem?> =
        combine(conversationDao.observeById(conversationId), conversations) { row, listed ->
            listed.firstOrNull { it.id == conversationId }
                ?: row?.run { ConversationItem(id, lineId, participants.split(','), "", unreadCount, updatedAt = 0) }
        }

    override fun messages(conversationId: String): Flow<List<MessageItem>> =
        messageDao.observeConversation(conversationId).map { rows -> rows.map { it.toItem() } }

    override suspend fun conversationFor(lineId: String, participants: List<String>): String {
        require(participants.isNotEmpty()) { "A conversation needs at least one participant" }
        val key = PhoneNumbers.conversationKey(lineId, participants)
        conversationDao.insertIfNew(
            ConversationEntity(key, lineId, PhoneNumbers.joinParticipants(participants), unreadCount = 0),
        )
        return key
    }

    // ---- Sending ------------------------------------------------------------------------------

    // Queuing outlives the caller: leaving the screen must not drop a message that was sent.
    override suspend fun send(conversationId: String, text: String?, attachments: List<OutgoingAttachment>) =
        appScope.async { queue(conversationId, text, attachments) }.await()

    override suspend fun retry(messageId: String) = appScope.async { queueAgain(messageId) }.await()

    private suspend fun queue(conversationId: String, text: String?, attachments: List<OutgoingAttachment>) {
        val body = text?.takeIf { it.isNotBlank() }
        require(body != null || attachments.isNotEmpty()) { "Nothing to send" }
        val messageId = UUID.randomUUID().toString()
        val files = copyAttachments(attachments)
        try {
            db.withTransaction {
                // Asked for here: the user may have signed out during the copying.
                val conversation =
                    requireNotNull(conversationDao.byId(conversationId)) { "Unknown conversation $conversationId" }
                val message = MessageEntity(
                    id = messageId,
                    conversationId = conversationId,
                    direction = MessageDirection.OUTBOUND,
                    from = line(conversation.lineId)?.number.orEmpty(),
                    text = body,
                    status = MessageStatus.QUEUED,
                    errorCode = null,
                    sentAt = clock(),
                )
                messageDao.upsert(listOf(message))
                messageDao.insertAttachments(
                    attachments.zip(files).mapIndexed { index, (attachment, file) ->
                        AttachmentEntity(
                            messageId = messageId,
                            position = index,
                            mediaId = null,
                            contentType = attachment.contentType,
                            fileName = attachment.fileName,
                            localPath = file.path,
                            sizeBytes = file.length(),
                        )
                    },
                )
            }
        } catch (e: Throwable) {
            files.forEach { it.delete() }
            throw e
        }
        scheduler.enqueue(messageId, conversationId)
    }

    private suspend fun queueAgain(messageId: String) {
        val message = db.withTransaction {
            val failed = messageDao.byId(messageId)
                ?.takeIf { it.direction == MessageDirection.OUTBOUND && it.status == MessageStatus.FAILED }
                ?: return@withTransaction null
            val replacement = failed.copy(
                id = UUID.randomUUID().toString(),
                status = MessageStatus.QUEUED,
                errorCode = null,
                sentAt = clock(),
                replaces = failed.id,
            )
            messageDao.upsert(listOf(replacement))
            messageDao.moveAttachments(failed.id, replacement.id)
            messageDao.delete(listOf(failed.id))
            replacement
        } ?: return
        scheduler.enqueue(message.id, message.conversationId)
    }

    /**
     * One delivery attempt for a QUEUED row: uploads attachments that have no media id yet, then
     * sends the message. Uploaded media ids are stored, so a later attempt does not upload again.
     *
     * @param finalAttempt turns a temporary failure into FAILED (retry budget exhausted).
     */
    suspend fun deliver(messageId: String, finalAttempt: Boolean = false): SendOutcome {
        val row = messageDao.withAttachments(messageId) ?: return SendOutcome.DONE
        val message = row.message
        if (message.direction != MessageDirection.OUTBOUND || message.status != MessageStatus.QUEUED) return SendOutcome.DONE
        val conversation = conversationDao.byId(message.conversationId) ?: return SendOutcome.DONE

        try {
            val mediaIds = row.inOrder().map { it.mediaId ?: upload(it) }
            backend.sendMessage(
                messageId,
                SendMessageRequest(
                    conversation.lineId, conversation.participants.split(','), message.text, mediaIds, message.replaces,
                ),
            )
            requestSync()
        } catch (e: BackendException) {
            when {
                // The message this one replaces did go out.
                e.code == BackendException.ALREADY_SENT -> {
                    messageDao.delete(listOf(messageId))
                    requestSync()
                }
                e.isTransient && !finalAttempt -> return SendOutcome.RETRY
                else -> fail(messageId, e.code)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Attachment of message $messageId is unreadable", e)
            fail(messageId, ERROR_ATTACHMENT)
        }
        return SendOutcome.DONE
    }

    private suspend fun upload(attachment: AttachmentEntity): String {
        val path = attachment.localPath ?: throw IOException("Attachment ${attachment.position} has no file")
        val bytes = withContext(Dispatchers.IO) { File(path).readBytes() }
        val ref = backend.uploadMedia(bytes, attachment.contentType, attachment.fileName)
        val size = ref.sizeBytes ?: bytes.size.toLong()
        messageDao.setAttachmentMedia(attachment.messageId, attachment.position, ref.id, size)
        return ref.id
    }

    /** Unless the change feed has already told that the message did arrive. */
    private suspend fun fail(messageId: String, code: String) = db.withTransaction {
        if (messageDao.byId(messageId)?.status == MessageStatus.QUEUED) {
            messageDao.setStatus(messageId, MessageStatus.FAILED, code)
        }
    }

    // ---- Read state ---------------------------------------------------------------------------

    override suspend fun markRead(conversationId: String) {
        val conversation = conversationDao.byId(conversationId) ?: return
        if (conversation.unreadCount == 0) return
        messageDao.latestInboundId(conversationId)?.let { scheduler.enqueueRead(it, conversationId) }
        conversationDao.setUnread(conversationId, 0)
        notifications.cancelMessage(conversationId)
    }

    // ---- Media --------------------------------------------------------------------------------

    override suspend fun ensureDownloaded(mediaId: String): String {
        val lock = downloadLocks.getOrPut(mediaId) { Mutex() }
        return try {
            lock.withLock {
                val attachment = messageDao.attachmentByMediaId(mediaId)
                attachment?.localPath?.takeIf { File(it).isFile }?.let { return@withLock it }
                val target = MessageFiles.mediaFile(context, mediaId, attachment?.contentType ?: "application/octet-stream")
                if (!target.isFile) {
                    val bytes = backend.downloadMedia(mediaId)
                    withContext(Dispatchers.IO) {
                        // Written under a temporary name so a partial file is never taken for a complete one.
                        val partial = File.createTempFile("download", ".part", target.parentFile)
                        try {
                            partial.writeBytes(bytes)
                            if (!partial.renameTo(target)) throw IOException("Cannot store media $mediaId")
                        } finally {
                            partial.delete()
                        }
                    }
                }
                messageDao.setAttachmentPath(mediaId, target.path)
                target.path
            }
        } finally {
            downloadLocks.remove(mediaId, lock)
        }
    }

    // ---- Helpers ------------------------------------------------------------------------------

    private suspend fun copyAttachments(attachments: List<OutgoingAttachment>): List<File> = withContext(Dispatchers.IO) {
        val copied = ArrayList<File>(attachments.size)
        try {
            attachments.forEach { copied += MessageFiles.copyOutgoing(context, it) }
        } catch (e: Throwable) {
            copied.forEach { it.delete() }
            throw e
        }
        copied
    }

    private fun line(lineId: String): Line? =
        (session.state.value as? SessionState.LoggedIn)?.account?.lines?.firstOrNull { it.id == lineId }

    private fun ConversationSummary.toItem() = ConversationItem(
        id = id,
        lineId = lineId,
        participants = participants.split(','),
        snippet = snippetOf(lastText, lastAttachmentType),
        unreadCount = unreadCount,
        updatedAt = lastAt,
    )

    private fun MessageWithAttachments.toItem() = MessageItem(
        id = message.id,
        conversationId = message.conversationId,
        direction = message.direction,
        from = message.from,
        text = message.text,
        attachments = inOrder().map { AttachmentItem(it.mediaId, it.contentType, it.fileName, it.localPath) },
        status = message.status,
        sentAt = message.sentAt,
    )

    private fun MessageWithAttachments.inOrder() = attachments.sortedBy { it.position }

    internal companion object {
        private const val TAG = "MessageRepository"
        const val ERROR_ATTACHMENT = "attachment_unreadable"
    }
}
