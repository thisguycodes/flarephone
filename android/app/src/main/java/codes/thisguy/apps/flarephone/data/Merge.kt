package codes.thisguy.apps.flarephone.data

import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageContent
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.open

/** What the user is to hear of. */
class News(
    val messages: List<NewMessage>,
    /** Read on another phone. */
    val read: List<String>,
    val missed: List<CallRecord>,
    /** The number of the first entry whose content cannot be opened. */
    val unreadable: Long? = null,
)

/** One that nobody has read. [text] is null if it cannot be shown, as while the phone is locked; [announced] says that the user has heard of it then. */
class NewMessage(val message: MessageRecord, val text: String?, val announced: Boolean)

/** Adds the changes in [rows]. Doing it again changes nothing. */
suspend fun merge(db: AppDatabase, rows: List<Waiting>): News = db.withTransaction {
    val messages = db.messageDao()
    val calls = db.callDao()
    val added = LinkedHashMap<String, Waiting>()
    val read = mutableListOf<String>()
    val missed = mutableListOf<CallRecord>()
    var unreadable: Long? = null
    for (row in rows) {
        when (val item = row.item) {
            is QueueItem.NewMessage -> {
                val content = row.content?.let {
                    db.contentKeyDao().byId(row.contentKeyId.orEmpty())?.key?.open<MessageContent>(it, Sealing.CONTENT, aad = item.message.id)
                }
                // Where the message has no text, a content belongs to it. The rest of it counts all the same.
                if (content == null && item.message.text == null && unreadable == null) unreadable = row.number
                // One that was announced without its text may be known already, if Android has copied the data since.
                if (messages.put(item.message, content, row.newFiles) || row.announced) added[item.message.id] = row
            }
            is QueueItem.NewStatus -> messages.byIds(listOf(item.messageId)).firstOrNull()
                ?.let { messages.upsert(if (row.number == null) it.settled(item) else it.advancedTo(item.attempt, item.status)) }
            is QueueItem.CallStarted ->
                if (row.number == null) calls.insertStart(item.toStart(telecomId = null))
                else calls.upsertStart(item.toStart(telecomId = calls.byId(item.callId)?.telecomId))
            is QueueItem.CallEnded -> {
                item.telecomId?.let { calls.setTelecomId(item.callId, it) }
                calls.end(item.toEnd(), fromBackend = row.number != null)?.takeIf { !row.announced }?.let { missed += it }
            }
            is QueueItem.Read -> {
                messages.setRead(item.messageIds)
                read += item.messageIds
            }
            is QueueItem.Lines -> error("never waits")
        }
    }
    // A read mark may have followed the message.
    val new = added.map { (id, row) -> messages.byIds(listOf(id)).single() to row.announced }
        .filter { (message) -> message.read == ReadState.UNREAD }
        .map { (message, announced) ->
            NewMessage(message, snippetOf(message.text, message.attachments.firstOrNull()?.contentType).ifEmpty { null }, announced)
        }
    News(new, read, missed, unreadable)
}

/** The same news, as far as a locked phone can tell. */
fun newsWhileLocked(rows: List<Waiting>): News {
    val new = rows.filter { !it.announced }
    fun isRead(id: String, after: Waiting) = rows.any { it.id > after.id && (it.item as? QueueItem.Read)?.messageIds?.contains(id) == true }
    val messages = rows.mapNotNull { row -> (row.item as? QueueItem.NewMessage)?.let { it.message to row } }
        .distinctBy { (message) -> message.id }
        .filter { (message, row) -> !row.announced && message.direction == MessageDirection.INBOUND && !isRead(message.id, row) }
        .map { (message) -> NewMessage(message.toRecord(content = null, ReadState.UNREAD), text = null, announced = false) }
    val missed = rows.filter { it.callId != null }.groupBy { it.callId }.values.mapNotNull { call ->
        // Only the first end counts: this phone and the backend both report it.
        val end = call.firstOrNull { it.item is QueueItem.CallEnded }?.takeIf { !it.announced } ?: return@mapNotNull null
        val start = call.firstOrNull { it.item is QueueItem.CallStarted && it.id < end.id } ?: return@mapNotNull null
        val ended = end.item as QueueItem.CallEnded
        val started = start.item as QueueItem.CallStarted
        CallRecord(
            started.callId, null, started.lineId, started.direction, started.remoteNumber, started.startedAt, ended.answeredAt, ended.endedAt,
            ended.endReason,
        ).takeIf { it.missed }
    }
    return News(messages, new.flatMap { (it.item as? QueueItem.Read)?.messageIds.orEmpty() }, missed)
}

/** True if the message is new. One that is known keeps its read mark, and its files unless they are [newFiles]. */
private suspend fun MessageDao.put(message: Message, content: MessageContent?, newFiles: Boolean): Boolean {
    val known = byIds(listOf(message.id)).firstOrNull()
    val read = if (message.direction == MessageDirection.INBOUND) ReadState.UNREAD else ReadState.READ
    upsert(
        known?.advancedTo(message.attempt, message.status, message.sentAt)
            ?.copy(from = message.from, attachments = if (newFiles && content != null) content.files else known.attachments)
            ?: message.toRecord(content, read),
    )
    return known == null
}

/**
 * What became of sending it, as far as this phone knows; the backend may have told more already. One that was not sent goes back
 * to the attempt before: what the backend says about the real one wins, and trying again repeats it.
 */
private fun MessageRecord.settled(news: QueueItem.NewStatus) = when {
    status != MessageStatus.QUEUED || attempt != news.attempt -> this
    news.status == MessageStatus.FAILED -> copy(status = MessageStatus.FAILED, attempt = attempt - 1)
    else -> copy(status = news.status)
}

// `?: text` is for what a backend has sealed in one part, see `sealFor` there. Remove it together with the other half.
internal fun Message.toRecord(content: MessageContent?, read: ReadState) = MessageRecord(
    id, Conversation.of(lineId, participants).id, direction, from, content?.text ?: text, content?.files.orEmpty(), status, sentAt, attempt, read,
)

internal fun QueueItem.CallStarted.toStart(telecomId: String?) =
    CallStart(callId, telecomId, lineId, direction, remoteNumber, startedAt)

internal fun QueueItem.CallEnded.toEnd() = CallEnd(callId, answeredAt, endedAt, endReason)
