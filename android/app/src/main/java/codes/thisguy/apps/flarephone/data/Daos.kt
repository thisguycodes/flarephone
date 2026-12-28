package codes.thisguy.apps.flarephone.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import codes.thisguy.apps.flarephone.backend.MessageStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface CallDao {
    @Query("SELECT * FROM calls ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<CallEntity>>

    @Query("SELECT * FROM calls WHERE telecomId = :telecomId LIMIT 1")
    suspend fun byTelecomId(telecomId: String): CallEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM calls WHERE callId = :callId AND endedAt IS NOT NULL)")
    suspend fun hasEnded(callId: String): Boolean

    @Upsert
    suspend fun upsert(call: CallEntity)

    /** Leaves the columns only this device knows as they are. */
    @Upsert(entity = CallEntity::class)
    suspend fun upsertHistory(calls: List<CallHistoryRow>)
}

@Dao
interface ConversationDao {
    /** Only conversations that hold a message, newest first. */
    @Query(
        """
        SELECT c.id, c.lineId, c.participants, c.unreadCount, m.text AS lastText, m.sentAt AS lastAt,
            (SELECT contentType FROM attachments WHERE messageId = m.id ORDER BY position LIMIT 1) AS lastAttachmentType
        FROM conversations c JOIN messages m ON m.id =
            (SELECT id FROM messages WHERE conversationId = c.id ORDER BY sentAt DESC, id DESC LIMIT 1)
        ORDER BY m.sentAt DESC
        """,
    )
    fun observeSummaries(): Flow<List<ConversationSummary>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observeById(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun byId(id: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfNew(conversation: ConversationEntity)

    @Upsert
    suspend fun upsert(conversations: List<ConversationEntity>)

    @Query("UPDATE conversations SET unreadCount = :count WHERE id = :id")
    suspend fun setUnread(id: String, count: Int)
}

@Dao
interface MessageDao {
    @Transaction
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY sentAt, id")
    fun observeConversation(conversationId: String): Flow<List<MessageWithAttachments>>

    @Transaction
    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun withAttachments(id: String): MessageWithAttachments?

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun byId(id: String): MessageEntity?

    /** Of [ids], those already stored. */
    @Query("SELECT id FROM messages WHERE id IN (:ids)")
    suspend fun existing(ids: List<String>): List<String>

    @Query(
        "SELECT id FROM messages WHERE conversationId = :conversationId AND direction = 'INBOUND' " +
            "ORDER BY sentAt DESC, id DESC LIMIT 1",
    )
    suspend fun latestInboundId(conversationId: String): String?

    @Upsert
    suspend fun upsert(messages: List<MessageEntity>)

    /** A stored attachment keeps its local file: the list never changes after creation. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAttachments(attachments: List<AttachmentEntity>)

    /** What has a file is uploaded again: the backend may have deleted the unused upload. */
    @Query(
        "UPDATE attachments SET messageId = :toMessageId, " +
            "mediaId = CASE WHEN localPath IS NULL THEN mediaId END WHERE messageId = :fromMessageId",
    )
    suspend fun moveAttachments(fromMessageId: String, toMessageId: String)

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun delete(ids: List<String>)

    @Query("UPDATE messages SET status = :status, errorCode = :errorCode WHERE id = :id")
    suspend fun setStatus(id: String, status: MessageStatus, errorCode: String?)

    @Query(
        "UPDATE attachments SET mediaId = :mediaId, sizeBytes = :sizeBytes " +
            "WHERE messageId = :messageId AND position = :position",
    )
    suspend fun setAttachmentMedia(messageId: String, position: Int, mediaId: String, sizeBytes: Long?)

    @Query("UPDATE attachments SET localPath = :localPath WHERE mediaId = :mediaId")
    suspend fun setAttachmentPath(mediaId: String, localPath: String)

    @Query("SELECT * FROM attachments WHERE mediaId = :mediaId LIMIT 1")
    suspend fun attachmentByMediaId(mediaId: String): AttachmentEntity?
}

@Dao
interface SyncStateDao {
    @Query("SELECT cursor FROM sync_state")
    suspend fun cursor(): String?

    @Upsert
    suspend fun save(state: SyncStateEntity)
}
