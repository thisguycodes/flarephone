package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.Serializable

/** The data of an FCM message (docs/backend-api.yaml, `x-fcm-messages`). What matters in it is sealed. */
sealed interface Push {
    /** The device it is meant for: after signing out, an earlier one can still get pushes here. */
    val deviceId: String

    /** A call is ringing. [call] is a [CallAlert], sealed for the key [keyId] and base64. */
    data class Call(override val deviceId: String, val keyId: String, val call: String) : Push

    /** An entry of the queue, without its payload if that does not fit into a push. */
    data class Entry(override val deviceId: String, val entry: QueueEntry) : Push

    companion object {
        /** Null if it is not one of ours. */
        fun parse(data: Map<String, String>): Push? {
            val deviceId = data["deviceId"] ?: return null
            val keyId = data["keyId"].orEmpty()
            data["call"]?.let { return Call(deviceId, keyId, it) }
            val number = data["number"]?.toLongOrNull() ?: return null
            val previous = data["previous"]?.toLongOrNull() ?: return null
            return Entry(deviceId, QueueEntry(number, previous, keyId, data["entry"].orEmpty()))
        }
    }
}

/** [last] is the number of the newest entry for this device, so that a gap shows at once. */
@Serializable
data class CallAlert(
    val callId: String,
    val lineId: String,
    /** Empty if the caller ID is withheld. */
    val from: String,
    val last: Long,
)
