package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.PushPayload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// ---- Session ----------------------------------------------------------------------------------

sealed interface SessionState {
    data object LoggedOut : SessionState
    data class LoggedIn(val account: Account, val selectedLineId: String?) : SessionState
}

interface SessionRepository {
    val state: StateFlow<SessionState>
    val selectedLine: Line?
    suspend fun login(username: String, password: String)
    suspend fun logout()
    /** Re-reads the account from the backend (lines, capabilities). */
    suspend fun refreshAccount()
    suspend fun selectLine(lineId: String)
}

/**
 * Whether [push] is for the signed-in account. The backend's device registration can outlive a
 * logout (the request failed, e.g. offline), so pushes may still arrive for an account that
 * is no longer signed in here, or for the previous user after another one signed in.
 */
fun SessionRepository.accepts(push: PushPayload): Boolean {
    val account = (state.value as? SessionState.LoggedIn)?.account ?: return false
    return push !is PushPayload.IncomingCall || push.userId == account.userId
}

// ---- Call history -----------------------------------------------------------------------------

data class CallRecord(
    val callId: String,
    /** UUID string from CallControlScope.getCallId(), for the system call-log CALL_BACK intent. */
    val telecomId: String?,
    val lineId: String,
    val direction: CallDirection,
    val remoteNumber: String,
    val displayName: String?,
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

interface CallLogRepository {
    val calls: Flow<List<CallRecord>>
    suspend fun upsert(record: CallRecord)
    suspend fun findByTelecomId(telecomId: String): CallRecord?
    suspend fun hasEnded(callId: String): Boolean
}

// ---- Messaging --------------------------------------------------------------------------------

data class ConversationItem(
    val id: String,
    val lineId: String,
    val participants: List<String>,
    val snippet: String,
    val unreadCount: Int,
    val updatedAt: Long,
)

data class AttachmentItem(
    val mediaId: String?,
    val contentType: String,
    val fileName: String?,
    /** Local file path once downloaded or picked; null until then. */
    val localPath: String?,
)

data class MessageItem(
    val id: String,
    val conversationId: String,
    val direction: MessageDirection,
    val from: String,
    val text: String?,
    val attachments: List<AttachmentItem>,
    val status: MessageStatus,
    val sentAt: Long,
)

data class OutgoingAttachment(val localPath: String, val contentType: String, val fileName: String?)

interface MessageRepository {
    /** Conversations for the list; ones that hold no message yet are left out. */
    val conversations: Flow<List<ConversationItem>>
    /** One conversation by id, including a new one without messages; null if it does not exist. */
    fun conversation(conversationId: String): Flow<ConversationItem?>
    fun messages(conversationId: String): Flow<List<MessageItem>>
    /** Creates the conversation row if it is new; returns its key. [participants] in wire form. */
    suspend fun conversationFor(lineId: String, participants: List<String>): String
    /** Stores the message locally as QUEUED and enqueues delivery (idempotent, retried). */
    suspend fun send(conversationId: String, text: String?, attachments: List<OutgoingAttachment>)
    /** Sends a failed message again, as a new one that replaces it. */
    suspend fun retry(messageId: String)
    suspend fun markRead(conversationId: String)
    /** Downloads an attachment if needed and returns the local path. */
    suspend fun ensureDownloaded(mediaId: String): String
}

// ---- Change feed ------------------------------------------------------------------------------

/** Applies GET /changes to the database until nothing is left. Concurrent calls run one after the other. */
fun interface ChangeSync {
    suspend fun sync()
}
