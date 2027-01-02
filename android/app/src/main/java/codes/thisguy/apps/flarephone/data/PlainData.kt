package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MessageStatus
import java.io.File

/**
 * A database that is not encrypted. It comes from an earlier version of the app, or from another phone with Android's copy (see
 * [codes.thisguy.apps.flarephone.CopyAgent]). Everything here can stop halfway and be done again.
 */
class PlainData(private val context: Context, private val phone: PhoneDatabase, private val identity: Identity) {
    private val file = context.getDatabasePath(NAME)
    private val pictures = File(context.filesDir, "messages")

    val exists: Boolean get() = isThere(context)

    private suspend fun <T> read(block: suspend (AppDatabase) -> T): T {
        val db = open(context, NAME)
        return try {
            block(db)
        } finally {
            db.close()
        }
    }

    /** At the start, before anything else uses the data. The phone may be locked. */
    suspend fun takeState() {
        val copy = context.getDatabasePath(COPY)
        val new = phone.stateDao().get() == null
        if (new && !exists && copy.exists()) copy.renameTo(file)
        // Otherwise it is left from a copy that this phone began to give away.
        context.deleteDatabase(COPY)
        if (!new || !exists) return
        val state = read { it.stateDao().get() } ?: return
        val isOurs = state.deviceId == null || state.deviceId == identity.deviceId
        phone.stateDao().save(
            // The other phone's queue and settings do not count here.
            if (isOurs) state.copy(deviceId = identity.deviceId)
            else state.copy(deviceId = identity.deviceId, last = 0, confirmed = 0, alwaysFlarephone = false, historyExpected = false),
        )
    }

    /** Moves everything into [db]. Throws [java.io.IOException] or [android.database.sqlite.SQLiteFullException] if there is no space. */
    suspend fun moveTo(db: AppDatabase) {
        read { old ->
            var last = ""
            while (true) {
                val page = old.messageDao().page(after = last, PAGE).ifEmpty { break }
                // What is there already keeps its files: another key would not open them.
                val known = db.messageDao().byIds(page.map { it.id }).map { it.id }.toSet()
                val new = page.filter { it.id !in known }.map { it.copy(attachments = encryptFiles(it)) }
                // First, or a break in between would leave a text that is never sent.
                new.filter { it.status == MessageStatus.QUEUED }.forEach { phone.outboxDao().put(it.toOutgoing()) }
                db.withTransaction { new.forEach { db.messageDao().upsert(it) } }
                page.forEach { message -> message.attachments.indices.forEach { plainFile(message.id, it).delete() } }
                last = page.last().id
            }
            db.withTransaction {
                old.callDao().starts().forEach { db.callDao().insertStart(it) }
                old.callDao().ends().forEach { db.callDao().insertEnd(it) }
            }
        }
        // Also what belongs to no message.
        pictures.deleteRecursively()
        context.deleteDatabase(NAME)
    }

    /** From Android's copy they come encrypted, with their keys. */
    private fun encryptFiles(message: MessageRecord) = message.attachments.mapIndexed { position, attachment ->
        val plain = plainFile(message.id, position)
        if (attachment.key != null || !plain.isFile) return@mapIndexed attachment
        attachment.copy(key = plain.inputStream().use { it.encryptTo(context.mediaFile(message.id, position)) })
    }

    private fun plainFile(messageId: String, position: Int) = File(pictures, "$messageId.$position")

    companion object {
        private const val NAME = "flarephone.db"
        private const val PAGE = 100

        /** What this phone gives to Android's copy. Not [NAME]: the app may be running, and would take it over itself. */
        const val COPY = "copy.db"

        fun isThere(context: Context) = context.getDatabasePath(NAME).exists()

        fun open(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                // They only ever held the data of the mock backend.
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2, 3)
                // One file, without a second one for the newest changes.
                .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
                .build()
    }
}

fun MessageRecord.toOutgoing() = Outgoing(id, conversationId, text, attachments, sentAt, attempt)
