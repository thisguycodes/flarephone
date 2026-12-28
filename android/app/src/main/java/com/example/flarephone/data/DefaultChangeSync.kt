package com.example.flarephone.data

import androidx.room.withTransaction
import com.example.flarephone.AppNotifications
import com.example.flarephone.MessageNotice
import com.example.flarephone.backend.BackendApi
import com.example.flarephone.backend.BackendException
import com.example.flarephone.backend.CallDirection
import com.example.flarephone.backend.CallInfo
import com.example.flarephone.backend.ChangesPage
import com.example.flarephone.backend.Message
import com.example.flarephone.backend.MessageDirection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class DefaultChangeSync(
    private val db: AppDatabase,
    private val backend: BackendApi,
    private val session: SessionRepository,
    private val notifications: AppNotifications,
    private val contactNames: ContactNames,
) : ChangeSync {
    private val mutex = Mutex()

    override suspend fun sync() = mutex.withLock {
        val user = signedInUser() ?: return@withLock
        var cursor = db.syncStateDao().cursor()
        // The first sync brings old messages; nobody wants to be told about those.
        val announce = cursor != null
        while (true) {
            val page = try {
                backend.getChanges(cursor)
            } catch (e: BackendException) {
                if (e.code != BackendException.CURSOR_EXPIRED || cursor == null) throw e
                cursor = null
                continue
            }
            if (!apply(user, page, announce) || !page.hasMore) return@withLock
            cursor = page.cursor
        }
    }

    /**
     * False if [user] is no longer signed in. A sign-out clears the tables after it has changed
     * the session state, so what arrives late is either dropped here or cleared with the rest.
     *
     * Not cancellable: once the page is stored, no later sync would announce its messages.
     */
    private suspend fun apply(user: String, page: ChangesPage, announce: Boolean): Boolean = withContext(NonCancellable) {
        val new = db.withTransaction { if (signedInUser() == user) store(page) else null } ?: return@withContext false
        val conversations = page.conversations.associateBy { it.id }
        conversations.values.filter { it.unreadCount == 0 }.forEach { notifications.cancelMessage(it.id) }
        if (announce) {
            new.filter { it.direction == MessageDirection.INBOUND }
                .groupBy { it.conversationId }
                .filterKeys { (conversations[it]?.unreadCount ?: 0) > 0 }
                .forEach { (id, messages) ->
                    val group = conversations.getValue(id).participants.size > 1
                    // In one go: Android drops updates of a notification that follow each other too fast.
                    notifications.showMessages(id, messages.sortedBy { it.sentAt }.map { it.toNotice() }, group)
                }
        }
        true
    }

    /** Returns the messages that were not stored before. */
    private suspend fun store(page: ChangesPage): List<Message> {
        val messageDao = db.messageDao()
        val known = messageDao.existing(page.messages.map { it.id }).toSet()
        db.conversationDao().upsert(
            page.conversations.map {
                ConversationEntity(it.id, it.lineId, PhoneNumbers.joinParticipants(it.participants), it.unreadCount)
            },
        )
        messageDao.upsert(page.messages.map { it.toEntity() })
        messageDao.insertAttachments(page.messages.flatMap { it.toAttachments() })
        messageDao.delete(page.deletedMessageIds)
        db.callDao().upsertHistory(page.calls.map { it.toHistoryRow() })
        db.syncStateDao().save(SyncStateEntity(cursor = page.cursor))
        return page.messages.filter { it.id !in known }
    }

    private suspend fun Message.toNotice() =
        MessageNotice(from, contactNames.nameFor(from), snippetOf(text, media.firstOrNull()?.contentType), sentAt)

    private fun signedInUser() = (session.state.value as? SessionState.LoggedIn)?.account?.userId
}

private fun Message.toEntity() = MessageEntity(id, conversationId, direction, from, text, status, errorCode, sentAt)

private fun Message.toAttachments() = media.mapIndexed { index, ref ->
    AttachmentEntity(id, index, ref.id, ref.contentType, ref.fileName, localPath = null, ref.sizeBytes)
}

private fun CallInfo.toHistoryRow() = CallHistoryRow(
    callId = callId,
    lineId = lineId,
    direction = direction,
    remoteNumber = if (direction == CallDirection.INBOUND) from else to,
    displayName = displayName,
    startedAt = startedAt,
    answeredAt = answeredAt,
    endedAt = endedAt,
    endReason = endReason,
)

/** One line for a message: its text, or what is attached. */
internal fun snippetOf(text: String?, firstAttachmentType: String?): String = when {
    !text.isNullOrBlank() -> text
    firstAttachmentType == null -> ""
    firstAttachmentType.startsWith("image/") -> "Photo"
    firstAttachmentType.startsWith("video/") -> "Video"
    firstAttachmentType.startsWith("audio/") -> "Audio"
    else -> "Attachment"
}
