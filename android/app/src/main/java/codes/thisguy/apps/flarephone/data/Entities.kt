package codes.thisguy.apps.flarephone.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Entity(tableName = "calls", indices = [Index("telecomId"), Index("startedAt")])
data class CallRecord(
    @PrimaryKey val callId: String,
    /** UUID string from CallControlScope.getCallId(), for the system call-log CALL_BACK intent. */
    val telecomId: String?,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val startedAt: Long,
    val answeredAt: Long?,
    val endedAt: Long?,
    val endReason: CallEndReason?,
) {
    val missed: Boolean
        get() = direction == CallDirection.INBOUND && answeredAt == null && endReason !in NOT_MISSED

    private companion object {
        /** Unanswered endings the user caused or that were handled on another device. */
        val NOT_MISSED = setOf(
            CallEndReason.DECLINED,
            CallEndReason.LOCAL_HANGUP,
            CallEndReason.ANSWERED_ELSEWHERE,
        )
    }
}

/** A call from the change feed: everything but the column only this device knows (telecomId). */
data class CallHistoryRow(
    val callId: String,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val startedAt: Long,
    val answeredAt: Long?,
    val endedAt: Long?,
    val endReason: CallEndReason?,
)

/** The people a line has a thread with. [id] stands for it in the database, routes and notifications. */
data class Conversation private constructor(val lineId: String, val participants: List<String>) {
    val id: String get() = "$lineId:${participants.joinToString(",")}"

    companion object {
        /** [participants] in wire form, in any order. */
        fun of(lineId: String, participants: List<String>) = Conversation(lineId, participants.distinct().sorted())

        /** Neither the id of a line contains a colon nor a participant a comma. */
        fun parse(id: String) = Conversation(id.substringBefore(':'), id.substringAfter(':', "").split(','))
    }
}

/** A conversation with its newest message; not a table. */
data class ConversationItem(
    val id: String,
    val text: String?,
    val attachments: List<Attachment>,
    val updatedAt: Long,
    val unreadCount: Int,
) {
    val participants: List<String> get() = Conversation.parse(id).participants
    val snippet: String get() = snippetOf(text, attachments.firstOrNull()?.contentType)
}

@Entity(tableName = "messages", indices = [Index("conversationId", "sentAt")])
data class MessageRecord(
    @PrimaryKey val id: String,
    /** See [Conversation.id]. */
    val conversationId: String,
    val direction: MessageDirection,
    /** Null for a message written here that the change feed has not returned yet. */
    @ColumnInfo(name = "sender") val from: String?,
    val text: String?,
    val attachments: List<Attachment>,
    val status: MessageStatus,
    val sentAt: Long,
    /** Known to this device only. */
    val unread: Boolean = false,
)

/** At the backend ([mediaId]) or, until the change feed has returned the message, a file here ([localPath]). */
@Serializable
data class Attachment(
    val contentType: String,
    val fileName: String?,
    val mediaId: String? = null,
    val localPath: String? = null,
)

class AttachmentsConverter {
    @TypeConverter
    fun toJson(attachments: List<Attachment>): String = Json.encodeToString(attachments)

    @TypeConverter
    fun fromJson(json: String): List<Attachment> = Json.decodeFromString(json)
}

/** How far the change feed has been read. One row; written in the transaction that applies a page. */
@Entity(tableName = "sync_state")
data class SyncState(
    val cursor: String,
    /** The end of the feed has been reached once: what comes from now on is news. */
    val caughtUp: Boolean,
    @PrimaryKey val id: Int = 0,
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
