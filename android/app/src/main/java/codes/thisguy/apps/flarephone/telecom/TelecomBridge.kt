package codes.thisguy.apps.flarephone.telecom

import android.annotation.SuppressLint
import android.media.AudioManager
import android.net.Uri
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Registers [session] with Telecom and suspends until Telecom has released the call (addCall
 * only returns then) or refused it. Never throws except for cancellation.
 *
 * [audioManager] is only used for the system microphone mute, which is the mute Telecom tracks.
 */
@SuppressLint("MissingPermission") // MANAGE_OWN_CALLS is a normal, manifest-only permission.
internal suspend fun hostCall(
    callsManager: CallsManager,
    session: CallSession,
    audioManager: AudioManager,
    /** What Telecom surfaces show for a withheld caller ID. */
    unknownCaller: String,
) {
    val call = session.state.value
    val attributes = CallAttributesCompat(
        displayName = call.displayName ?: PhoneNumbers.format(call.remoteNumber).ifBlank { unknownCaller },
        address = Uri.fromParts("tel", call.remoteNumber, null),
        direction = if (call.direction == CallDirection.INBOUND) {
            CallAttributesCompat.DIRECTION_INCOMING
        } else {
            CallAttributesCompat.DIRECTION_OUTGOING
        },
        callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
        callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE,
    )
    try {
        // The four callbacks only flip session state and return: backend and media work runs in
        // the session's own scope, so Telecom's 5 s callback limit is always met.
        withCollectors { collectors ->
            callsManager.addCall(
                attributes,
                onAnswer = { session.onTelecomAnswer() },
                onDisconnect = { session.onTelecomDisconnect() },
                onSetActive = { session.onTelecomSetActive() },
                onSetInactive = { session.onTelecomSetInactive() },
            ) {
                val handle = ControlScopeHandle(this, audioManager)
                Log.i(CALL_TAG, "accepted by Telecom")
                session.attachTelecom(handle)
                collectors.launch { isMuted.forward("isMuted") { session.onTelecomMuted(it) } }
                collectors.launch {
                    availableEndpoints.forward("availableEndpoints") { endpoints ->
                        handle.endpoints = endpoints
                        session.onRoutesChanged(endpoints.map { it.toAudioRoute() })
                    }
                }
                collectors.launch {
                    currentCallEndpoint.forward("currentCallEndpoint") { session.onCurrentRouteChanged(it.toAudioRoute()) }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The message can name the caller, so only the type is logged.
        Log.w(CALL_TAG, "Telecom call failed: ${e.javaClass.simpleName}")
    }
}

/**
 * Runs [host] with a scope for the flows of the call, and cancels that scope when [host] returns.
 * `addCall` waits for everything launched in its own block, and its flows never complete.
 */
internal suspend fun withCollectors(host: suspend (CoroutineScope) -> Unit) = coroutineScope {
    host(this)
    coroutineContext.cancelChildren()
}

private suspend fun <T> Flow<T>.forward(name: String, sink: (T) -> Unit) {
    try {
        collect { sink(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(CALL_TAG, "$name stopped: ${e.javaClass.simpleName}")
    }
}

private fun CallEndpointCompat.toAudioRoute() = AudioRoute(
    id = identifier.toString(),
    name = name.toString(),
    type = when (type) {
        CallEndpointCompat.TYPE_EARPIECE -> AudioRouteType.EARPIECE
        CallEndpointCompat.TYPE_SPEAKER -> AudioRouteType.SPEAKER
        CallEndpointCompat.TYPE_BLUETOOTH -> AudioRouteType.BLUETOOTH
        CallEndpointCompat.TYPE_WIRED_HEADSET -> AudioRouteType.WIRED_HEADSET
        CallEndpointCompat.TYPE_STREAMING -> AudioRouteType.STREAMING
        else -> AudioRouteType.UNKNOWN
    },
)

private class ControlScopeHandle(
    private val control: CallControlScope,
    private val audioManager: AudioManager,
) : TelecomCallHandle {
    /** Endpoints as last reported by Telecom; requestEndpointChange only accepts these objects. */
    @Volatile
    var endpoints: List<CallEndpointCompat> = emptyList()

    override val telecomId: String = control.getCallId().uuid.toString()

    override suspend fun answer() = request { control.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }

    override suspend fun setActive() = request { control.setActive() }

    override suspend fun setInactive() = request { control.setInactive() }

    override suspend fun disconnect(cause: TelecomDisconnect) = request {
        control.disconnect(
            DisconnectCause(
                when (cause) {
                    TelecomDisconnect.LOCAL -> DisconnectCause.LOCAL
                    TelecomDisconnect.REMOTE -> DisconnectCause.REMOTE
                    TelecomDisconnect.REJECTED -> DisconnectCause.REJECTED
                    TelecomDisconnect.MISSED -> DisconnectCause.MISSED
                },
            ),
        )
    }

    override suspend fun requestRoute(routeId: String): Boolean {
        val endpoint = endpoints.firstOrNull { it.identifier.toString() == routeId } ?: return false
        return request { control.requestEndpointChange(endpoint) }
    }

    override fun setMicrophoneMuted(muted: Boolean) {
        // CallControlScope only reports mute (isMuted); the state itself is the system
        // microphone mute. Telecom observes the change and reports it back through isMuted,
        // so every Telecom surface shows the same state as the app.
        audioManager.isMicrophoneMute = muted
    }

    private suspend inline fun request(block: () -> CallControlResult): Boolean = try {
        val result = block()
        if (result is CallControlResult.Error) Log.w(CALL_TAG, "Telecom refused a request: code=${result.errorCode}")
        result is CallControlResult.Success
    } catch (e: CancellationException) {
        // The Telecom scope may already be gone while the caller is still alive.
        currentCoroutineContext().ensureActive()
        false
    } catch (e: Exception) {
        Log.w(CALL_TAG, "Telecom request failed: ${e.javaClass.simpleName}")
        false
    }
}
