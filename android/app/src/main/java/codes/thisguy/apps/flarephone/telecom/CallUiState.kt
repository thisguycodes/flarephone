package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason

/** Logcat tag of all call events. Never log phone numbers, tokens or SDP under it. */
internal const val CALL_TAG = "FlareCall"

enum class CallPhase { RINGING, DIALING, CONNECTING, ACTIVE, ENDED }

enum class AudioRouteType { EARPIECE, SPEAKER, BLUETOOTH, WIRED_HEADSET, STREAMING, UNKNOWN }

data class AudioRoute(val id: String, val name: String, val type: AudioRouteType)

/** UI-facing snapshot of a call. */
data class CallUiState(
    val callId: String,
    val direction: CallDirection,
    val lineId: String,
    val remoteNumber: String,
    val displayName: String?,
    val phase: CallPhase,
    val muted: Boolean = false,
    /** Microphone and remote audio are off. Telecom can ask for it before the call is connected. */
    val held: Boolean = false,
    val currentRoute: AudioRoute? = null,
    val availableRoutes: List<AudioRoute> = emptyList(),
    /** Epoch ms when the call became active; null before that. */
    val connectedAt: Long? = null,
    val endReason: CallEndReason? = null,
    val dtmfSupported: Boolean = true,
)
