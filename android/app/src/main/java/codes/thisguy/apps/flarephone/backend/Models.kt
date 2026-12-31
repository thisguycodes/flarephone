package codes.thisguy.apps.flarephone.backend

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Wire models for the app-facing backend API. The normative definition is docs/backend-api.yaml;
 * every type here maps 1:1 to a schema of the same name there. Phone numbers are E.164 or short
 * codes, all timestamps are Unix epoch milliseconds.
 */

// ---- Auth / account -------------------------------------------------------------------------

@Serializable
data class LoginRequest(val username: String, val password: String)

@Serializable
data class LoginResponse(val token: String)

@Serializable
data class Account(val userId: String, val displayName: String, val lines: List<Line>)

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

@Serializable
data class CallInfo(
    val callId: String,
    val direction: CallDirection,
    val lineId: String,
    val from: String,
    val to: String,
    val state: CallState,
    val endReason: CallEndReason? = null,
    val startedAt: Long,
    val answeredAt: Long? = null,
    val endedAt: Long? = null,
)

@Serializable
data class PlaceCallRequest(val lineId: String, val to: String)

/**
 * SDP offer for one WebRTC session of a call. [session] is an opaque key naming the
 * PeerConnection; the app publishes its microphone on session "publish".
 */
@Serializable
data class MediaOfferRequest(val session: String, val sdpOffer: String)

@Serializable
data class MediaAnswerResponse(val session: String, val sdpAnswer: String)

/** The app's SDP answer to a [CallEvent.MediaOffer] for the same [session]. */
@Serializable
data class RenegotiateRequest(val session: String, val sdpAnswer: String)

@Serializable
enum class DeclineReason {
    @SerialName("declined") DECLINED,
    @SerialName("busy") BUSY,
    /** This phone could not present the call; it counts as missed. */
    @SerialName("failed") FAILED,
}

@Serializable
data class DeclineRequest(val reason: DeclineReason)

@Serializable
data class DtmfRequest(val digits: String)

// ---- Call event stream (WebSocket GET /calls/{callId}/events) -----------------------------------

@Serializable
sealed interface CallEvent {
    @Serializable
    @SerialName("state")
    data class State(val state: CallState, val endReason: CallEndReason? = null) : CallEvent

    /**
     * The backend (on behalf of the SFU) offers remote audio. If [session] names a session the
     * app has not seen, the app creates a new PeerConnection for it. Reply with
     * POST /calls/{callId}/media/renegotiate.
     */
    @Serializable
    @SerialName("media_offer")
    data class MediaOffer(val session: String, val sdpOffer: String) : CallEvent
}

// ---- Change feed and messaging ----------------------------------------------------------------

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

/** One page of `GET /changes`: the current state of everything that changed after a cursor. */
@Serializable
data class ChangesPage(
    val messages: List<Message> = emptyList(),
    /** Ended calls only. */
    val calls: List<CallInfo> = emptyList(),
    val cursor: String,
    val hasMore: Boolean,
)

@Serializable
data class Message(
    val id: String,
    val lineId: String,
    val direction: MessageDirection,
    val from: String,
    /** The remote parties: one for SMS, several for group MMS. */
    val participants: List<String>,
    val text: String? = null,
    val media: List<MediaRef> = emptyList(),
    val status: MessageStatus,
    val sentAt: Long,
)

@Serializable
data class MediaRef(val id: String, val contentType: String, val fileName: String? = null)

@Serializable
data class SendMessageRequest(val lineId: String, val to: List<String>, val text: String? = null)

/** A file sent along with a [SendMessageRequest]. */
class MessageFile(val file: File, val contentType: String, val fileName: String?)

// ---- Errors -----------------------------------------------------------------------------------

@Serializable
data class ApiError(val code: String, val message: String = "")

/** Thrown by every [BackendApi] call on a non-2xx response or transport failure. */
class BackendException(
    val httpStatus: Int,
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    companion object {
        const val CALL_GONE = "call_gone"
        const val LINE_BUSY = "line_busy"
        const val NOT_SUPPORTED = "not_supported"
        const val UNAUTHORIZED = "unauthorized"
        const val NETWORK = "network"
    }
}
