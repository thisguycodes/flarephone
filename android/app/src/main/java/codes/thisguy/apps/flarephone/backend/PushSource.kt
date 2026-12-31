package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.flow.Flow

/**
 * Optionally implemented by a [BackendApi] that produces push payloads in-process (the mock
 * flavor's fake backend). The app container routes them exactly like FCM data messages.
 */
interface PushSource {
    /** Encrypted, as in the data key [PushPayload.DATA_KEY] of an FCM message. */
    val pushes: Flow<String>
}

/** Optionally implemented by a [BackendApi] that can script an inbound call (mock flavor only). */
interface IncomingCallSimulator {
    /** Makes [from] call the first line; returns the new call id. */
    fun simulateIncomingCall(from: String = "+12025550123"): String
}
