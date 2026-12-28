package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.PushPayload
import kotlinx.coroutines.flow.StateFlow

/** Logcat tag of all call events. Never log phone numbers, tokens or SDP under it. */
internal const val CALL_TAG = "FlareCall"

enum class CallPhase { RINGING, DIALING, CONNECTING, ACTIVE, HELD, ENDED }

enum class AudioRouteType { EARPIECE, SPEAKER, BLUETOOTH, WIRED_HEADSET, STREAMING, UNKNOWN }

data class AudioRoute(val id: String, val name: String, val type: AudioRouteType)

/** Where in the app a call was answered. */
enum class AnswerSource { SCREEN, NOTIFICATION }

/** UI-facing snapshot of the single call the app can hold at a time. */
data class CallUiState(
    val callId: String,
    val direction: CallDirection,
    val lineId: String,
    val remoteNumber: String,
    val displayName: String?,
    val phase: CallPhase,
    val muted: Boolean = false,
    val currentRoute: AudioRoute? = null,
    val availableRoutes: List<AudioRoute> = emptyList(),
    /** Epoch ms when the call became active; null before that. */
    val connectedAt: Long? = null,
    val endReason: CallEndReason? = null,
    val dtmfSupported: Boolean = true,
)

/**
 * Single entry point for call control, used by UI, push handling and notification actions.
 * Implemented by `DefaultCallManager`, which drives `CallService` (androidx.core.telecom),
 * the backend and the media engine. The app holds at most one call. An incoming call that cannot
 * be taken (another call exists, setup is incomplete) is declined and recorded as missed.
 */
interface CallManager {
    /** The current call, or null. An ENDED call stays visible briefly, then becomes null. */
    val call: StateFlow<CallUiState?>

    /** Registers the app with Telecom. Call once at process start. */
    fun register()

    /** Does nothing while another call exists or [CallingSetup] is not ready. */
    fun placeCall(lineId: String, number: String, displayName: String? = null)
    fun onIncomingCallPush(push: PushPayload.IncomingCall)

    /** Does nothing unless [callId] is the ringing call. Connects once the call screen is resumed. */
    fun answer(callId: String, source: AnswerSource)
    fun decline()
    fun hangup()
    fun setMuted(muted: Boolean)
    fun setHeld(held: Boolean)
    fun selectRoute(routeId: String)
    fun sendDtmf(digits: String)

    /** Reported by the call screen; a call only gets the microphone while it is resumed. */
    fun setCallScreenResumed(resumed: Boolean)

    /** Hangs up the current call, if any; returns once the backend has been told, or after 10 s. */
    suspend fun endCall()
}
