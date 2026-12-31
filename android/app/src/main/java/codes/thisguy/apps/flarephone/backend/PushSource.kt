package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.flow.Flow

/**
 * Optionally implemented by a [BackendApi] that produces push payloads in-process (the mock
 * flavor's fake backend). The app container routes them exactly like FCM data messages.
 */
interface PushSource {
    /** The data of FCM messages, see [Push]. */
    val pushes: Flow<Map<String, String>>
}
