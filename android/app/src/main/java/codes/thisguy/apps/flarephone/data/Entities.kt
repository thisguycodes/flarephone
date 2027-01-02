package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.SealingKey
import java.io.File
import kotlinx.serialization.Serializable

/** That a call began. It may still be going on. */
@Entity(tableName = "calls", indices = [Index("telecomId"), Index("startedAt")])
data class CallStart(
    @PrimaryKey val callId: String,
    /** UUID string from CallControl.getCallId(), for the system call-log CALL_BACK intent. Known to this device only. */
    val telecomId: String?,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val startedAt: Long,
)

/** How a call ended. It can be known before the [CallStart]. */
@Entity(tableName = "call_ends")
data class CallEnd(
    @PrimaryKey val callId: String,
    val answeredAt: Long?,
    val endedAt: Long,
    val endReason: CallEndReason,
)

/** A [CallStart] with its [CallEnd], if that is known; not a table. */
data class CallRecord(
    val callId: String,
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
        get() = direction == CallDirection.INBOUND && endReason != null && answeredAt == null && endReason !in NOT_MISSED

    private companion object {
        /** Unanswered endings the user caused or that were handled on another device. */
        val NOT_MISSED = setOf(
            CallEndReason.DECLINED,
            CallEndReason.LOCAL_HANGUP,
            CallEndReason.ANSWERED_ELSEWHERE,
        )
    }
}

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
    /** Null for a message written here until the backend has returned it. */
    @ColumnInfo(name = "sender") val from: String?,
    val text: String?,
    val attachments: List<Attachment>,
    val status: MessageStatus,
    val sentAt: Long,
    /** Counts how often the user had it sent, from 1. */
    val attempt: Int,
    val read: ReadState = ReadState.READ,
) {
    /** News about a sending that is older than what is known changes nothing. */
    fun advancedTo(attempt: Int, status: MessageStatus, sentAt: Long = this.sentAt): MessageRecord {
        val older = attempt < this.attempt || attempt == this.attempt && status.rank < this.status.rank
        return if (older) this else copy(attempt = attempt, status = status, sentAt = sentAt)
    }
}

private val MessageStatus.rank: Int
    get() = when (this) {
        MessageStatus.QUEUED -> 0
        MessageStatus.SENT, MessageStatus.RECEIVED -> 1
        MessageStatus.DELIVERED, MessageStatus.FAILED -> 2
    }

enum class ReadState {
    UNREAD,
    /** The backend does not know yet. */
    READ_HERE,
    READ,
}

/** Its file is [mediaFile], encrypted with [key], base64. Without a key the file has never been here. */
@Serializable
data class Attachment(val contentType: String, val fileName: String?, val key: String? = null)

fun Context.mediaFile(messageId: String, position: Int): File =
    File(File(filesDir, "media").apply { mkdirs() }, "$messageId.$position")

/** A key pair for the content of messages. The newest public half is [codes.thisguy.apps.flarephone.backend.Identity.contentKey]. */
@Entity(tableName = "content_key")
class ContentKey(@PrimaryKey val id: String, val key: SealingKey)

/** Earlier versions stored more about an [Attachment]; that is ignored. */
class JsonConverters {
    @TypeConverter
    fun attachmentsToJson(attachments: List<Attachment>): String = BackendJson.encodeToString(attachments)

    @TypeConverter
    fun attachmentsFromJson(json: String): List<Attachment> = BackendJson.decodeFromString(json)

    @TypeConverter
    fun linesToJson(lines: List<Line>): String = BackendJson.encodeToString(lines)

    @TypeConverter
    fun linesFromJson(json: String): List<Line> = BackendJson.decodeFromString(json)

    @TypeConverter
    fun itemToJson(item: QueueItem): String = BackendJson.encodeToString(item)

    @TypeConverter
    fun itemFromJson(json: String): QueueItem = BackendJson.decodeFromString(json)

    @TypeConverter
    fun keyToJson(key: SealingKey): String = BackendJson.encodeToString(key)

    @TypeConverter
    fun keyFromJson(json: String): SealingKey = BackendJson.decodeFromString(json)
}

/** Whose data this is and how far it goes. One row; none while nobody is signed in. */
@Entity(tableName = "state")
data class AppState(
    /** The user's id at Google. */
    val ownerId: String,
    val email: String,
    val name: String,
    val lines: List<Line> = emptyList(),
    val selectedLineId: String? = null,
    /** The number of the newest queue entry stored here. */
    val last: Long = 0,
    /** Up to here the backend knows that everything is stored here. */
    val confirmed: Long = 0,
    /** The installation that [last] and [confirmed] belong to. See [PlainData.takeState]. */
    val deviceId: String?,
    /** Calls dialled in the phone's own Phone app start with Flarephone, without a question. */
    @ColumnInfo(defaultValue = "0") val alwaysFlarephone: Boolean = false,
    /**
     * The history of another phone is on its way here. The status or read mark of a message can now come before the message,
     * and has no effect then. So nothing is confirmed, and afterwards the queue is read from its start once more.
     */
    @ColumnInfo(defaultValue = "0") val historyExpected: Boolean = false,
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
