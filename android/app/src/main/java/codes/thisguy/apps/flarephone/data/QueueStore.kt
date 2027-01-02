package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.open
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The only way for a change to get into the database, whether it comes by push, as the reply to an own request, from the queue,
 * or from a call on this phone. It first waits in the [PhoneDatabase], which is there while the phone is locked, too. [settle]
 * merges it into the [AppDatabase].
 */
class QueueStore(
    private val context: Context,
    private val phone: PhoneDatabase,
    private val vault: Vault,
    private val identity: Identity,
    private val notifications: AppNotifications,
    private val contactNames: ContactNames,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Held only while storing, never during a request. */
    private val lock = Mutex()

    /** Never held by the main thread, which may be busy: a push would have to wait for it. */
    private val settling = Mutex()

    /** Stores an entry that follows the last one. False if something is missing: then the queue has to be read. */
    suspend fun accept(entry: QueueEntry): Boolean = lock.withLock {
        val last = phone.stateDao().get()?.last ?: return false
        if (entry.number <= last) return true
        if (entry.previous != last || entry.payload.isEmpty() || identity.key(entry.keyId) == null) return false
        apply(listOf(entry))
        true
    }

    /** Stores the [entries] that the backend returned as those after number [after]. */
    suspend fun store(entries: List<QueueEntry>, after: Long): Unit = lock.withLock {
        // The queue was started over since [after] was read: what comes before them would be skipped.
        if ((phone.stateDao().get()?.last ?: return) < after) return
        apply(entries)
        // Entries that this phone has never seen were deleted.
        if (after > 0 && entries.isNotEmpty() && entries.first().previous != after) notifications.showNotice(Notice.GAP)
    }

    /** The next run of [Sync] reads the queue from its start. False, and nothing changes, if no history was expected. */
    suspend fun stopExpectingHistory(): Boolean = lock.withLock { phone.stateDao().stopExpectingHistory() > 0 }

    /** What this phone itself knows of a call. [quiet]: the user has seen it. */
    suspend fun add(items: List<QueueItem>, quiet: Boolean) = withContext(NonCancellable) {
        phone.waitingDao().insert(items.map { Waiting(it, number = null, clock(), announced = quiet) })
        settle()
    }

    /** An own message is [status] now, as far as this phone knows. */
    suspend fun finish(message: Outgoing, status: MessageStatus) = withContext(NonCancellable) {
        phone.withTransaction {
            phone.outboxDao().delete(message.messageId, message.attempt)
            phone.waitingDao().insert(listOf(Waiting(QueueItem.NewStatus(message.messageId, message.attempt, status), number = null, clock())))
        }
        settle()
    }

    /** Not cancellable: once the entries are stored, nothing would announce them later. */
    private suspend fun apply(entries: List<QueueEntry>) = withContext(NonCancellable) {
        val unreadable = mutableListOf<Long>()
        phone.withTransaction {
            val state = phone.stateDao().get() ?: return@withTransaction
            var lines = state.lines
            val new = entries.filter { it.number > state.last }
            for (entry in new) {
                when (val item = identity.key(entry.keyId)?.open<QueueItem>(entry.payload, Sealing.ENTRY)) {
                    // It counts as stored: it would stay unreadable and hold up everything after it.
                    null -> unreadable += entry.number
                    is QueueItem.Lines -> lines = item.lines
                    else -> {
                        val newFiles = item is QueueItem.NewMessage && fetchFiles(item.message, entry.number)
                        phone.waitingDao().insert(listOf(Waiting(item, entry.number, clock(), entry.contentKeyId, entry.content, newFiles)))
                    }
                }
            }
            if (new.isNotEmpty()) phone.stateDao().save(state.copy(lines = lines, last = new.last().number))
        }
        // The number of an entry is its time.
        unreadable.firstOrNull()?.let { notifications.showNotice(Notice.UNREADABLE_ENTRY, it) }
        settle()
    }

    /** False if all files are here already. Otherwise all come from this entry: each entry has other keys. */
    private suspend fun fetchFiles(message: Message, entry: Long): Boolean {
        val missing = phone.fileDao().of(message.id).isNotEmpty() || (0 until message.files).any { !context.mediaFile(message.id, it).isFile }
        if (missing) phone.fileDao().upsert(List(message.files) { MissingFile(message.id, it, entry) })
        return missing
    }

    /** Merges what waits, and tells the user. While the phone is locked it only tells, without texts. */
    suspend fun settle() = withContext(NonCancellable + Dispatchers.IO) {
        settling.withLock {
            val db = vault.open()
            val rows = phone.waitingDao().all().ifEmpty { return@withLock }
            announce(if (db == null) newsWhileLocked(rows) else merge(db, rows))
            val last = rows.last().id
            // The start and the end of a call stay for a day: they tell a locked phone who it was, and that it is over.
            phone.withTransaction {
                phone.waitingDao().setAnnounced(last)
                if (db != null) phone.waitingDao().delete(last, clock() - TimeUnit.DAYS.toMillis(1))
            }
        }
    }

    private suspend fun announce(news: News) {
        if (news.read.isNotEmpty()) notifications.cancelRead(news.read)
        news.messages.groupBy { it.message.conversationId }.forEach { (id, new) ->
            val group = Conversation.parse(id).participants.size > 1
            // In one go: Android drops updates of a notification that follow each other too fast.
            notifications.showMessages(id, new.sortedBy { it.message.sentAt }.map { it.toNotice() }, group)
        }
        news.missed.forEach { notifications.showMissedCall(it, contactNames.nameFor(it.remoteNumber)) }
        news.unreadable?.let { notifications.showNotice(Notice.UNREADABLE_ENTRY, it) }
    }

    private suspend fun NewMessage.toNotice(): MessageNotice {
        val sender = message.from.orEmpty()
        return MessageNotice(message.id, sender, contactNames.nameFor(sender), text, message.sentAt, announced)
    }
}
