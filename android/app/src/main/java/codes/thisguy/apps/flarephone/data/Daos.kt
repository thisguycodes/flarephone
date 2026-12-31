package codes.thisguy.apps.flarephone.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import codes.thisguy.apps.flarephone.backend.MessageStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface CallDao {
    @Query("SELECT * FROM calls ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<CallRecord>>

    @Query("SELECT * FROM calls WHERE telecomId = :telecomId LIMIT 1")
    suspend fun byTelecomId(telecomId: String): CallRecord?

    @Query("SELECT EXISTS(SELECT 1 FROM calls WHERE callId = :callId AND endedAt IS NOT NULL)")
    suspend fun hasEnded(callId: String): Boolean

    @Upsert
    suspend fun upsert(call: CallRecord)

    /** Leaves the columns only this device knows as they are. */
    @Upsert(entity = CallRecord::class)
    suspend fun upsertHistory(calls: List<CallHistoryRow>)
}

@Dao
interface MessageDao {
    /** Newest first. With MAX() SQLite takes the other columns from the newest message. */
    @Query(
        "SELECT conversationId AS id, text, attachments, MAX(sentAt) AS updatedAt, SUM(unread) AS unreadCount " +
            "FROM messages GROUP BY conversationId ORDER BY updatedAt DESC",
    )
    fun observeConversations(): Flow<List<ConversationItem>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY sentAt, id")
    fun observeConversation(conversationId: String): Flow<List<MessageRecord>>

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<MessageRecord>

    @Query("SELECT * FROM messages WHERE status = 'QUEUED' ORDER BY sentAt")
    suspend fun queued(): List<MessageRecord>

    @Upsert
    suspend fun upsert(messages: List<MessageRecord>)

    /** What became of a queued message, unless the change feed has already told. */
    @Query("UPDATE messages SET status = :status WHERE id = :id AND status = 'QUEUED'")
    suspend fun settle(id: String, status: MessageStatus)

    @Query("UPDATE messages SET status = 'QUEUED', sentAt = :now WHERE id = :id AND status = 'FAILED'")
    suspend fun queueAgain(id: String, now: Long)

    @Query("UPDATE messages SET unread = 0 WHERE conversationId = :conversationId AND unread")
    suspend fun markRead(conversationId: String)
}

@Dao
interface SyncStateDao {
    @Query("SELECT * FROM sync_state")
    suspend fun get(): SyncState?

    @Upsert
    suspend fun save(state: SyncState)
}
