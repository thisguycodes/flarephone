package codes.thisguy.apps.flarephone.data

import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.open
import codes.thisguy.apps.flarephone.data.Attachment.Place
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The only way anything from the backend gets into the database: the entries of this device's queue,
 * whether they come by push, as the reply to an own request, or from the queue itself.
 */
class QueueStore(
    private val db: AppDatabase,
    private val identity: Identity,
    private val notifications: AppNotifications,
    private val contactNames: ContactNames,
) {
    /** Held only while storing, never during a request. */
    private val lock = Mutex()

    /** Stores an entry that follows the last one. False if something is missing: then the queue has to be read. */
    suspend fun accept(entry: QueueEntry): Boolean = lock.withLock {
        val last = db.stateDao().get()?.last ?: return false
        if (entry.number <= last) return true
        if (entry.previous != last || entry.payload.isEmpty() || identity.key(entry.keyId) == null) return false
        apply(listOf(entry), after = last)
    }

    /** Stores the [entries] that the backend returned as those after number [after]. */
    suspend fun store(entries: List<QueueEntry>, after: Long) = lock.withLock {
        val stored = apply(entries, after)
        // Entries that this phone has never seen were deleted.
        if (stored && after > 0 && entries.isNotEmpty() && entries.first().previous != after) notifications.showNotice(Notice.GAP)
    }

    /**
     * False, and nothing is stored, if [Restore] has started the queue over since [after] was read. Not
     * cancellable: once the entries are stored, nothing would announce them later.
     */
    private suspend fun apply(entries: List<QueueEntry>, after: Long): Boolean = withContext(NonCancellable) {
        val added = mutableListOf<String>()
        val read = mutableListOf<String>()
        val missed = mutableListOf<CallRecord>()
        val unreadable = mutableListOf<Long>()
        val stored = db.withTransaction {
            val state = db.stateDao().get()
            if (state == null || state.last < after) return@withTransaction false
            var lines = state.lines
            val new = entries.filter { it.number > state.last }
            for (entry in new) {
                when (val item = identity.open<QueueItem>(entry.keyId, entry.payload, Sealing.ENTRY)) {
                    is QueueItem.NewMessage -> if (put(item.message, entry.number)) added += item.message.id
                    is QueueItem.NewStatus -> db.messageDao().byIds(listOf(item.messageId)).firstOrNull()
                        ?.let { db.messageDao().upsert(it.advancedTo(item.attempt, item.status)) }
                    is QueueItem.EndedCall -> {
                        val call = item.call.toRecord()
                        if (put(call) && call.missed) missed += call
                    }
                    is QueueItem.Read -> {
                        db.messageDao().setRead(item.messageIds)
                        read += item.messageIds
                    }
                    is QueueItem.Lines -> lines = item.lines
                    // It counts as stored: it would stay unreadable and hold up everything after it.
                    null -> unreadable += entry.number
                }
            }
            if (new.isNotEmpty()) db.stateDao().save(state.copy(lines = lines, last = new.last().number))
            true
        }
        // A read mark may have followed the message.
        announce(db.messageDao().byIds(added).filter { it.read == ReadState.UNREAD })
        db.messageDao().byIds(read).map { it.conversationId }.distinct()
            .forEach { if (!db.messageDao().hasUnread(it)) notifications.cancelMessage(it) }
        missed.forEach { notifications.showMissedCall(it, contactNames.nameFor(it.remoteNumber)) }
        // The number of an entry is its time.
        unreadable.firstOrNull()?.let { notifications.showNotice(Notice.UNREADABLE_ENTRY, it) }
        stored
    }

    /** True if the message is new. One that is known keeps its read mark and the files that are here. */
    private suspend fun put(message: Message, number: Long): Boolean {
        val known = db.messageDao().byIds(listOf(message.id)).firstOrNull()
        val read = if (message.direction == MessageDirection.INBOUND) ReadState.UNREAD else ReadState.READ
        db.messageDao().upsert(
            known?.advancedTo(message.attempt, message.status, message.sentAt)?.copy(
                from = message.from,
                // The backend has the files of every entry, but not every file got into the backup.
                attachments = known.attachments.map {
                    if (it.place == Place.HERE || it.place == Place.AT_SERVER) it else it.copy(place = Place.AT_SERVER, entry = number)
                },
            ) ?: message.toRecord(Place.AT_SERVER, number, read),
        )
        return known == null
    }

    /** True if the call is new. One that is known ended on this phone, which has announced it if it was missed. */
    private suspend fun put(call: CallRecord): Boolean {
        val known = db.callDao().byIds(listOf(call.callId)).firstOrNull()
        db.callDao().upsert(call.copy(telecomId = known?.telecomId))
        return known == null
    }

    private suspend fun announce(messages: List<MessageRecord>) = messages.groupBy { it.conversationId }.forEach { (id, new) ->
        val group = Conversation.parse(id).participants.size > 1
        // In one go: Android drops updates of a notification that follow each other too fast.
        notifications.showMessages(id, new.sortedBy { it.sentAt }.map { it.toNotice() }, group)
    }

    private suspend fun MessageRecord.toNotice(): MessageNotice {
        val sender = from.orEmpty()
        return MessageNotice(sender, contactNames.nameFor(sender), snippetOf(text, attachments.firstOrNull()?.contentType), sentAt)
    }
}

/** [place] is where its files are. */
internal fun Message.toRecord(place: Place, entry: Long?, read: ReadState) = MessageRecord(
    id, Conversation.of(lineId, participants).id, direction, from, text,
    attachments = media.map { Attachment(it.contentType, it.fileName, place, entry) },
    status, sentAt, attempt, read,
)

internal fun CallInfo.toRecord() = CallRecord(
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
