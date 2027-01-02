package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.Upsert
import codes.thisguy.apps.flarephone.Encryption
import codes.thisguy.apps.flarephone.KeystoreKey
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.encrypted
import kotlinx.coroutines.flow.Flow

/** What is needed while the phone is locked: whose phone this is, and what is on its way in or out. */
@Database(entities = [AppState::class, Waiting::class, MissingFile::class, Outgoing::class], version = 1)
@TypeConverters(JsonConverters::class)
abstract class PhoneDatabase : RoomDatabase() {
    abstract fun stateDao(): StateDao
    abstract fun waitingDao(): WaitingDao
    abstract fun fileDao(): FileDao
    abstract fun outboxDao(): OutboxDao

    companion object {
        const val NAME = "phone.db"

        fun open(context: Context, encryption: Encryption) =
            encrypted(context, PhoneDatabase::class.java, NAME, KeystoreKey.PUSH, encryption)
                // Not WAL: that file would keep a text long after it has been sent and deleted here.
                .setJournalMode(JournalMode.TRUNCATE)
                .build()
    }
}

/** A change that waits until it can be merged into the [AppDatabase]. */
@Entity(tableName = "waiting", indices = [Index("callId")])
data class Waiting(
    val item: QueueItem,
    /** Of its queue entry; null if this phone itself reports it. */
    val number: Long?,
    val time: Long,
    /** The rest of a message as it came: it opens only with a key from the [AppDatabase]. */
    val contentKeyId: String? = null,
    val content: String? = null,
    /** The files of the message are fetched from this entry, so they have the keys in [content]. */
    val newFiles: Boolean = false,
    /** The user has been told, or need not be. */
    val announced: Boolean = false,
    /** Of the call, for its start and its end. */
    val callId: String? = (item as? QueueItem.CallStarted)?.callId ?: (item as? QueueItem.CallEnded)?.callId,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
)

/** A file that is still to be fetched, from the queue entry with this number. */
@Entity(tableName = "file", primaryKeys = ["messageId", "position"])
data class MissingFile(val messageId: String, val position: Int, val entry: Long)

/** A message that the backend does not have yet, as in [MessageRecord]. */
@Entity(tableName = "outbox")
data class Outgoing(
    @PrimaryKey val messageId: String,
    val conversationId: String,
    val text: String?,
    val attachments: List<Attachment>,
    val sentAt: Long,
    val attempt: Int,
)

@Dao
interface WaitingDao {
    @Insert
    suspend fun insert(waiting: List<Waiting>)

    @Query("SELECT * FROM waiting ORDER BY id")
    suspend fun all(): List<Waiting>

    @Query("SELECT * FROM waiting WHERE callId = :callId")
    suspend fun ofCall(callId: String): List<Waiting>

    /** Up to the row [last]. */
    @Query("UPDATE waiting SET announced = 1 WHERE id <= :last")
    suspend fun setAnnounced(last: Long)

    /** Up to the row [last]. Calls stay until they are from before [time]. */
    @Query("DELETE FROM waiting WHERE id <= :last AND (callId IS NULL OR time < :time)")
    suspend fun delete(last: Long, time: Long)
}

@Dao
interface FileDao {
    @Upsert
    suspend fun upsert(files: List<MissingFile>)

    @Query("SELECT * FROM file ORDER BY entry, messageId, position")
    suspend fun all(): List<MissingFile>

    @Query("SELECT * FROM file")
    fun observe(): Flow<List<MissingFile>>

    @Query("SELECT * FROM file WHERE messageId = :messageId")
    suspend fun of(messageId: String): List<MissingFile>

    /** Not if it is to be fetched from another entry by now. */
    @Query("DELETE FROM file WHERE messageId = :messageId AND position = :position AND entry = :entry")
    suspend fun delete(messageId: String, position: Int, entry: Long)
}

@Dao
interface OutboxDao {
    @Upsert
    suspend fun put(message: Outgoing)

    @Query("SELECT * FROM outbox ORDER BY sentAt")
    suspend fun all(): List<Outgoing>

    @Query("DELETE FROM outbox WHERE messageId = :messageId AND attempt = :attempt")
    suspend fun delete(messageId: String, attempt: Int)
}
