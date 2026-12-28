package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** The JSON value of the data key `payload` of an FCM message (docs/backend-api.md). */
@Serializable
sealed interface PushPayload {
    /** Sent with high priority as soon as the backend knows the caller. */
    @Serializable
    @SerialName("incoming_call")
    data class IncomingCall(
        val callId: String,
        /** Whose call it is; the device may have a new user by now. */
        val userId: String,
        val lineId: String,
        /** Empty if the caller ID is withheld. */
        val from: String,
        val displayName: String? = null,
        /** Milliseconds the call could still be answered when the backend sent the push. */
        val ttlMs: Long,
    ) : PushPayload {
        /**
         * How long the device may ring, counted from receipt of the push. Capped, so that a wrong
         * value cannot make the phone ring without end: the event stream stops it earlier.
         */
        val ringTimeoutMs: Long get() = ttlMs.coerceAtMost(MAX_RING_MS)

        companion object {
            /** Twice Cloudflare's default 30 s decision window. */
            const val MAX_RING_MS = 60_000L
        }
    }

    /** Something new in GET /changes. */
    @Serializable
    @SerialName("message")
    data class Message(val messageId: String) : PushPayload

    companion object {
        /** Null for a payload this build cannot use: unknown type, missing property, no ring time. */
        fun decode(data: Map<String, String>): PushPayload? = try {
            data["payload"]?.let { BackendJson.decodeFromString(serializer(), it) }
                ?.takeUnless { it is IncomingCall && it.ttlMs <= 0 }
        } catch (e: SerializationException) {
            null
        }
    }
}
