package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.data.Attachment
import codes.thisguy.apps.flarephone.data.decrypt
import codes.thisguy.apps.flarephone.data.decryptedLength
import java.io.File
import java.io.InputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Wire models for the app-facing backend API. The normative definition is docs/backend-api.yaml;
 * every type here maps 1:1 to a schema of the same name there. Phone numbers are E.164 or short
 * codes, all timestamps are Unix epoch milliseconds.
 */

// ---- Auth / account -------------------------------------------------------------------------

@Serializable
data class LoginRequest(
    val idToken: String,
    val deviceId: String,
    val publicKey: String,
    val contentKey: String?,
    /** The answer to [ApiError.challenge]. */
    val integrityToken: String? = null,
)

/** [otherDevices]: the user is signed in on another one, too. */
@Serializable
data class LoginResponse(val token: String, val otherDevices: Boolean)

@Serializable
class PublicKeys(val publicKeys: List<String>)

@Serializable
data class RenewRequest(val nextToken: String)

@Serializable
data class Line(
    val id: String,
    val number: String,
    /** Country of [number], ISO 3166-1 alpha-2: how numbers entered for this line are read. */
    val countryIso: String,
    val label: String,
)

// ---- Calls ----------------------------------------------------------------------------------

@Serializable
enum class CallDirection {
    @SerialName("inbound") INBOUND,
    @SerialName("outbound") OUTBOUND,
}

@Serializable
enum class CallState {
    /** Inbound call pending at Cloudflare (SIP_CALL_STATUS_PENDING); the device should ring. */
    @SerialName("ringing") RINGING,
    /** Outbound call requested; the far end has not answered yet. */
    @SerialName("dialing") DIALING,
    /** Answer was requested and accepted by the backend; media is being set up. */
    @SerialName("connecting") CONNECTING,
    @SerialName("connected") CONNECTED,
    @SerialName("ended") ENDED,
}

@Serializable
enum class CallEndReason {
    @SerialName("local_hangup") LOCAL_HANGUP,
    @SerialName("remote_hangup") REMOTE_HANGUP,
    /** Caller hung up before the call was answered. */
    @SerialName("caller_cancelled") CALLER_CANCELLED,
    /** Nobody answered inside the Cloudflare decision window (30 s by default). */
    @SerialName("timeout") TIMEOUT,
    @SerialName("declined") DECLINED,
    @SerialName("busy") BUSY,
    /** Another device of the same user answered. */
    @SerialName("answered_elsewhere") ANSWERED_ELSEWHERE,
    @SerialName("failed") FAILED,
    @SerialName("unknown") UNKNOWN,
}

/** [sdpOffer] is the app's offer for its microphone. */
@Serializable
data class PlaceCallRequest(val lineId: String, val to: String, val sdpOffer: String)

@Serializable
data class SdpOffer(val sdpOffer: String)

@Serializable
data class SdpAnswer(val sdpAnswer: String)

@Serializable
enum class HangupReason {
    /** The user rejected a ringing call. */
    @SerialName("declined") DECLINED,
    /** This phone already has a call; it counts as missed. */
    @SerialName("busy") BUSY,
    /** This phone could not present or carry the call. */
    @SerialName("failed") FAILED,
}

/** Without a [reason] the user hung up. */
@Serializable
data class HangupRequest(val reason: HangupReason? = null)

@Serializable
data class DtmfRequest(val digits: String)

// ---- Call event stream (WebSocket GET /calls/{callId}/events) -----------------------------------

@Serializable
sealed interface CallEvent {
    @Serializable
    @SerialName("state")
    data class State(val state: CallState, val endReason: CallEndReason? = null) : CallEvent

    /** The far end's audio, offered on behalf of the SFU. The reply is [BackendApi.answerMedia]. */
    @Serializable
    @SerialName("media_offer")
    data class MediaOffer(val sdpOffer: String) : CallEvent
}

// ---- Queue ------------------------------------------------------------------------------------

/** Asks for the entries after number [after]; 0 starts from the beginning. */
@Serializable
data class QueueRequest(val after: Long, val publicKey: String, val contentKey: String?, val installationId: String? = null)

/** [more] entries are waiting; it is time to [renew] the token. */
@Serializable
data class QueuePage(val entries: List<QueueEntry>, val more: Boolean, val renew: Boolean)

/**
 * One change, sealed for this device ([SealingKey]). [previous] is the number of the entry before
 * it, 0 for the first. [payload] is a [QueueItem], sealed and base64, and [content] the [MessageContent] of a message, sealed
 * for the other key.
 */
@Serializable
data class QueueEntry(
    val number: Long,
    val previous: Long,
    // Both empty only in a push that has no room for them.
    val keyId: String = "",
    val payload: String = "",
    val contentKeyId: String? = null,
    val content: String? = null,
)

@Serializable
sealed interface QueueItem {
    @Serializable
    @SerialName("message")
    data class NewMessage(val message: Message) : QueueItem

    @Serializable
    @SerialName("status")
    data class NewStatus(val messageId: String, val attempt: Int, val status: MessageStatus) : QueueItem

    /** The only place with the number of the other party; [remoteNumber] is empty if the caller ID is withheld. */
    @Serializable
    @SerialName("call_started")
    data class CallStarted(
        val callId: String,
        val lineId: String,
        val direction: CallDirection,
        val remoteNumber: String,
        val startedAt: Long,
    ) : QueueItem

    @Serializable
    @SerialName("call_ended")
    data class CallEnded(
        val callId: String,
        val endReason: CallEndReason = CallEndReason.UNKNOWN,
        val answeredAt: Long? = null,
        val endedAt: Long,
        /** See [codes.thisguy.apps.flarephone.data.CallStart]. Never on the wire. */
        val telecomId: String? = null,
    ) : QueueItem

    @Serializable
    @SerialName("read")
    data class Read(val messageIds: List<String>) : QueueItem

    @Serializable
    @SerialName("lines")
    data class Lines(val lines: List<Line>) : QueueItem
}

/** Everything up to [number] is stored here and may be deleted. */
@Serializable
data class ConfirmRequest(val number: Long, val publicKey: String, val contentKey: String?)

/** It is time for new key pairs: [rotate]. */
@Serializable
data class ConfirmReply(val rotate: Boolean)

@Serializable
data class ReadRequest(val messageIds: List<String>)

/** The entry that the app's own request has put into its queue. */
@Serializable
data class Receipt(val entry: QueueEntry? = null)

// ---- Messaging ---------------------------------------------------------------------------------

@Serializable
enum class MessageDirection {
    @SerialName("inbound") INBOUND,
    @SerialName("outbound") OUTBOUND,
}

@Serializable
enum class MessageStatus {
    /** Only on this device: the backend has not accepted the message yet. Never on the wire. */
    QUEUED,
    @SerialName("sent") SENT,
    @SerialName("delivered") DELIVERED,
    @SerialName("failed") FAILED,
    @SerialName("received") RECEIVED,
}

@Serializable
data class Message(
    val id: String,
    val lineId: String,
    val direction: MessageDirection,
    val from: String,
    /** The remote parties: one for SMS, several for group MMS. */
    val participants: List<String>,
    /** Only from a backend that did not have a content key of this phone yet, see [MessageContent]. */
    val text: String? = null,
    /** How many. */
    val files: Int = 0,
    val status: MessageStatus,
    val sentAt: Long,
    /** Counts how often the user had it sent, from 1. */
    val attempt: Int,
)

/** The part of a [Message] that only an unlocked phone can read. */
@Serializable
data class MessageContent(val text: String? = null, val files: List<Attachment> = emptyList())

@Serializable
data class SendMessageRequest(
    val lineId: String,
    val to: List<String>,
    val text: String? = null,
    val attempt: Int,
)

/** A file sent along with a [SendMessageRequest]; here it is encrypted with [key]. */
class MessageFile(private val file: File, private val key: String, val contentType: String, val fileName: String?) {
    val length: Long get() = decryptedLength(file.length())
    fun open(): InputStream = file.decrypt(key)
}

// ---- Errors -----------------------------------------------------------------------------------

@Serializable
data class ApiError(
    val code: String,
    val message: String = "",
    /** With [BackendException.INTEGRITY_REQUIRED]: the request hash for Play Integrity. */
    val challenge: String? = null,
)

/** Thrown by every [BackendApi] call on a non-2xx response or transport failure. */
class BackendException(
    val httpStatus: Int,
    val code: String,
    override val message: String,
    cause: Throwable? = null,
    val challenge: String? = null,
) : Exception(message, cause) {
    companion object {
        const val CALL_GONE = "call_gone"
        const val INTEGRITY_FAILED = "integrity_failed"
        const val INTEGRITY_REQUIRED = "integrity_required"
        const val LINE_BUSY = "line_busy"
        const val NOT_ALLOWED = "not_allowed"
        const val NOT_SUPPORTED = "not_supported"
        const val UNAUTHORIZED = "unauthorized"
        const val NETWORK = "network"
    }
}
