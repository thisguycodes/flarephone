package codes.thisguy.apps.flarephone.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import codes.thisguy.apps.flarephone.backend.MessageStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface CallDao {
    @Query("SELECT * FROM calls LEFT JOIN call_ends USING (callId) ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<CallRecord>>

    @Query("SELECT * FROM calls LEFT JOIN call_ends USING (callId) ORDER BY startedAt, callId")
    suspend fun all(): List<CallRecord>

    @Query("SELECT * FROM calls LEFT JOIN call_ends USING (callId) WHERE callId = :callId")
    suspend fun byId(callId: String): CallRecord?

    @Query("SELECT * FROM calls WHERE telecomId = :telecomId LIMIT 1")
    suspend fun byTelecomId(telecomId: String): CallStart?

    @Query("SELECT EXISTS (SELECT * FROM call_ends WHERE callId = :callId)")
    suspend fun hasEnded(callId: String): Boolean

    @Upsert
    suspend fun upsertStart(start: CallStart)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertStart(start: CallStart)

    @Query("UPDATE calls SET telecomId = :telecomId WHERE callId = :callId")
    suspend fun setTelecomId(callId: String, telecomId: String)

    /**
     * Stores the end of a call. Returns the call if it was missed and its end was not known yet: whoever is first
     * announces it. What the backend says replaces what this phone has stored, never the other way round.
     */
    @Transaction
    suspend fun end(end: CallEnd, fromBackend: Boolean): CallRecord? {
        val first = insertEnd(end) != -1L
        if (!first && fromBackend) updateEnd(end)
        return if (first) byId(end.callId)?.takeIf { it.missed } else null
    }

    /** -1 if there is one already. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEnd(end: CallEnd): Long

    @Update
    suspend fun updateEnd(end: CallEnd)
}

@Dao
interface MessageDao {
    /** Newest first. With MAX() SQLite takes the other columns from the newest message. */
    @Query(
        "SELECT conversationId AS id, text, attachments, MAX(sentAt) AS updatedAt, SUM(read = 'UNREAD') AS unreadCount " +
            "FROM messages GROUP BY conversationId ORDER BY updatedAt DESC",
    )
    fun observeConversations(): Flow<List<ConversationItem>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY sentAt, id")
    fun observeConversation(conversationId: String): Flow<List<MessageRecord>>

    @Query("SELECT * FROM messages ORDER BY sentAt, id")
    suspend fun all(): List<MessageRecord>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Int

    /** All of them in parts: start after "", then after the last id of the part before. */
    @Query("SELECT * FROM messages WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun page(after: String, limit: Int): List<MessageRecord>

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<MessageRecord>

    @Query("SELECT * FROM messages WHERE status = 'QUEUED' ORDER BY sentAt")
    suspend fun queued(): List<MessageRecord>

    /** With files in [place], an [Attachment.Place]. */
    @Query("SELECT * FROM messages WHERE attachments LIKE '%\"' || :place || '\"%' ORDER BY sentAt")
    suspend fun withFiles(place: String): List<MessageRecord>

    @Upsert
    suspend fun upsert(message: MessageRecord)

    /** Changes nothing if the file is not in [from] any more. */
    @Transaction
    suspend fun setPlace(id: String, position: Int, place: Attachment.Place, from: Attachment.Place) {
        val message = byIds(listOf(id)).single()
        if (message.attachments[position].place != from) return
        val attachments = message.attachments.toMutableList()
        attachments[position] = attachments[position].copy(place = place, entry = null)
        upsert(message.copy(attachments = attachments))
    }

    /** What became of a queued message, unless the queue has already told. */
    @Query("UPDATE messages SET status = :status WHERE id = :id AND attempt = :attempt AND status = 'QUEUED'")
    suspend fun settle(id: String, attempt: Int, status: MessageStatus)

    /** "Not sent", in the attempt before: what the backend says about the real one wins, and trying again repeats it. */
    @Query("UPDATE messages SET status = 'FAILED', attempt = attempt - 1 WHERE status = 'QUEUED' AND sentAt < :before")
    suspend fun giveUpQueued(before: Long)

    @Query("UPDATE messages SET status = 'QUEUED', attempt = attempt + 1, sentAt = :now WHERE id = :id AND status = 'FAILED'")
    suspend fun queueAgain(id: String, now: Long)

    /** Returns how many were unread. */
    @Query("UPDATE messages SET read = 'READ_HERE' WHERE conversationId = :conversationId AND read = 'UNREAD'")
    suspend fun markRead(conversationId: String): Int

    @Query("SELECT id FROM messages WHERE read = 'READ_HERE' LIMIT :limit")
    suspend fun readHere(limit: Int): List<String>

    /** The backend knows it. */
    @Query("UPDATE messages SET read = 'READ' WHERE id IN (:ids)")
    suspend fun setRead(ids: List<String>)

    @Query("SELECT EXISTS (SELECT * FROM messages WHERE conversationId = :conversationId AND read = 'UNREAD')")
    suspend fun hasUnread(conversationId: String): Boolean
}

@Dao
interface StateDao {
    @Query("SELECT * FROM state")
    fun observe(): Flow<AppState?>

    @Query("SELECT * FROM state")
    suspend fun get(): AppState?

    @Upsert
    suspend fun save(state: AppState)

    @Query("UPDATE state SET selectedLineId = :lineId")
    suspend fun selectLine(lineId: String)

    @Query("UPDATE state SET alwaysFlarephone = :always")
    suspend fun setAlwaysFlarephone(always: Boolean)

    /** The name and the address of the same user can change. */
    @Query("UPDATE state SET email = :email, name = :name")
    suspend fun rename(email: String, name: String)

    @Query("UPDATE state SET confirmed = :number")
    suspend fun setConfirmed(number: Long)

    @Query("UPDATE state SET historyExpected = 1")
    suspend fun expectHistory()

    /** Only for [QueueStore.stopExpectingHistory]. Returns 0 if none was expected. */
    @Query("UPDATE state SET historyExpected = 0, last = 0 WHERE historyExpected")
    suspend fun stopExpectingHistory(): Int
}
