package codes.thisguy.apps.flarephone.data

import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reads the account and applies GET /changes to the database until nothing is left. */
class ChangeSync(
    private val db: AppDatabase,
    private val backend: BackendApi,
    private val session: SessionRepository,
    private val notifications: AppNotifications,
    private val contactNames: ContactNames,
    /** The feed has been read to its end. */
    private val onComplete: () -> Unit,
) {
    private val mutex = Mutex()

    /** Concurrent calls run one after the other. */
    suspend fun sync() = mutex.withLock {
        session.refreshAccount()
        do {
            val state = db.syncStateDao().get()
            val page = backend.getChanges(state?.cursor)
            apply(page, news = state?.caughtUp == true)
        } while (page.hasMore)
        onComplete()
    }

    /**
     * Until the feed has been read to its end once, it brings old messages and calls: they count as
     * seen, and nobody wants to be told about them. A call that already has a row ended on this
     * phone, which has announced it if it was missed.
     *
     * Not cancellable: once the page is stored, no later sync would announce what it brought.
     */
    private suspend fun apply(page: ChangesPage, news: Boolean) = withContext(NonCancellable) {
        val messages = db.messageDao()
        val calls = page.calls.map { it.toRecord() }
        val (known, knownCalls) = db.withTransaction {
            val known = messages.byIds(page.messages.map { it.id }).associateBy { it.id }
            messages.upsert(
                page.messages.map {
                    it.toRecord(unread = known[it.id]?.unread ?: (news && it.direction == MessageDirection.INBOUND))
                },
            )
            val knownCalls = db.callDao().byIds(calls.map { it.callId }).associateBy { it.callId }
            calls.forEach { db.callDao().upsert(it.copy(telecomId = knownCalls[it.callId]?.telecomId)) }
            db.syncStateDao().save(SyncState(page.cursor, caughtUp = news || !page.hasMore))
            known to knownCalls
        }
        // The backend has these files now.
        known.values.flatMap { it.attachments }.mapNotNull { it.localPath }.forEach { File(it).delete() }
        if (!news) return@withContext
        announce(page.messages.filter { it.id !in known && it.direction == MessageDirection.INBOUND })
        calls.filter { it.missed && it.callId !in knownCalls }
            .forEach { notifications.showMissedCall(it, contactNames.nameFor(it.remoteNumber)) }
    }

    private suspend fun announce(messages: List<Message>) = messages.groupBy { it.conversation }.forEach { (thread, new) ->
        // In one go: Android drops updates of a notification that follow each other too fast.
        notifications.showMessages(thread.id, new.sortedBy { it.sentAt }.map { it.toNotice() }, thread.participants.size > 1)
    }

    private suspend fun Message.toNotice() =
        MessageNotice(from, contactNames.nameFor(from), snippetOf(text, media.firstOrNull()?.contentType), sentAt)
}

private val Message.conversation get() = Conversation.of(lineId, participants)

private fun Message.toRecord(unread: Boolean) = MessageRecord(
    id, conversation.id, direction, from, text,
    attachments = media.map { Attachment(it.contentType, it.fileName, mediaId = it.id) },
    status, sentAt, unread,
)

private fun CallInfo.toRecord() = CallRecord(
    callId = callId,
    telecomId = null,
    lineId = lineId,
    direction = direction,
    remoteNumber = if (direction == CallDirection.INBOUND) from else to,
    startedAt = startedAt,
    answeredAt = answeredAt,
    endedAt = endedAt,
    endReason = endReason,
)
