package codes.thisguy.apps.flarephone.data

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus

@Entity(tableName = "calls", indices = [Index("telecomId"), Index("startedAt")])
data class CallEntity(
    @PrimaryKey val callId: String,
    val telecomId: String?,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val displayName: String?,
    val startedAt: Long,
    val answeredAt: Long?,
    val endedAt: Long?,
    val endReason: CallEndReason?,
)

/** A call from the change feed: everything but the column only this device knows (telecomId). */
data class CallHistoryRow(
    val callId: String,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val displayName: String?,
    val startedAt: Long,
    val answeredAt: Long?,
    val endedAt: Long?,
    val endReason: CallEndReason?,
)

@Entity(tableName = "conversations")
data class ConversationEntity(
    /** See [PhoneNumbers.conversationKey]. */
    @PrimaryKey val id: String,
    val lineId: String,
    /** Comma-joined, in key order. */
    val participants: String,
    val unreadCount: Int,
)

@Entity(tableName = "messages", indices = [Index("conversationId", "sentAt")])
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val direction: MessageDirection,
    @ColumnInfo(name = "sender") val from: String,
    val text: String?,
    val status: MessageStatus,
    val errorCode: String?,
    val sentAt: Long,
    /** Outbound and not accepted yet: the failed message this one replaces. */
    val replaces: String? = null,
)

@Entity(
    tableName = "attachments",
    primaryKeys = ["messageId", "position"],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("mediaId")],
)
data class AttachmentEntity(
    val messageId: String,
    val position: Int,
    val mediaId: String?,
    val contentType: String,
    val fileName: String?,
    val localPath: String?,
    val sizeBytes: Long?,
)

data class MessageWithAttachments(
    @Embedded val message: MessageEntity,
    @Relation(parentColumn = "id", entityColumn = "messageId")
    val attachments: List<AttachmentEntity>,
)

/** How far the change feed has been read. One row; written in the transaction that applies a page. */
@Entity(tableName = "sync_state")
data class SyncStateEntity(@PrimaryKey val id: Int = 0, val cursor: String)

/** A conversation with its newest message; not a table. */
data class ConversationSummary(
    val id: String,
    val lineId: String,
    val participants: String,
    val unreadCount: Int,
    val lastText: String?,
    val lastAttachmentType: String?,
    val lastAt: Long,
)
