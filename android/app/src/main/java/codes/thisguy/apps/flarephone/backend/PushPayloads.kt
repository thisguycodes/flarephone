package codes.thisguy.apps.flarephone.backend

/**
 * The data of an FCM message (docs/backend-api.yaml, `x-fcm-messages`): an entry of the queue, without its
 * payload if that does not fit into a push.
 *
 * [deviceId] is the device it is meant for: after signing out, an earlier one can still get pushes here.
 */
data class Push(val deviceId: String, val entry: QueueEntry) {
    companion object {
        /** Null if it is not one of ours. */
        fun parse(data: Map<String, String>): Push? {
            val deviceId = data["deviceId"] ?: return null
            val number = data["number"]?.toLongOrNull() ?: return null
            val previous = data["previous"]?.toLongOrNull() ?: return null
            val entry = QueueEntry(number, previous, data["keyId"].orEmpty(), data["entry"].orEmpty(), data["contentKeyId"], data["content"])
            return Push(deviceId, entry)
        }
    }
}
