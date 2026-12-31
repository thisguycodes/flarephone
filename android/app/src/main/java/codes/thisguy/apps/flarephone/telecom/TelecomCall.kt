package codes.thisguy.apps.flarephone.telecom

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.OutcomeReceiver
import android.os.Process
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.os.asOutcomeReceiver
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Has no connections. Telecom binds it for a few seconds before [CallEventCallback.onAnswer], and the
 * binding allows the app to open its call screen from the background.
 */
class CallScreenPermit : ConnectionService()

/**
 * Telecom wants a component as the name of the account; it does not start or bind it. It must not be
 * [CallScreenPermit]: Telecom refuses a [ConnectionService] for calls made with addCall.
 */
private fun phoneAccount(context: Context) =
    PhoneAccountHandle(ComponentName(context, CallService::class.java), "calls", Process.myUserHandle())

/** Tells Telecom that this app has calls of its own. Needed once per install; repeating it is harmless. */
fun registerPhoneAccount(context: Context) {
    val account = PhoneAccount.builder(phoneAccount(context), context.getString(R.string.app_name))
        .setCapabilities(
            PhoneAccount.CAPABILITY_SELF_MANAGED or PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS,
        )
        // Some manufacturers' Telecom fails without extras, says the source of androidx.core.telecom.
        .setExtras(Bundle())
        .build()
    context.getSystemService(TelecomManager::class.java).registerPhoneAccount(account)
}

/** Asks Telecom to take [session]. The session is told when Telecom has accepted it, or fails. */
@SuppressLint("MissingPermission") // MANAGE_OWN_CALLS is a normal, manifest-only permission.
internal fun addToTelecom(context: Context, session: CallSession) {
    val call = session.state.value
    val attributes = CallAttributes.Builder(
        phoneAccount(context),
        if (call.direction == CallDirection.INBOUND) CallAttributes.DIRECTION_INCOMING else CallAttributes.DIRECTION_OUTGOING,
        call.displayName
            ?: PhoneNumbers.format(call.remoteNumber).ifBlank { context.getString(R.string.unknown_caller) },
        Uri.fromParts("tel", call.remoteNumber, null),
    ).setCallCapabilities(CallAttributes.SUPPORTS_SET_INACTIVE).build()
    val callbacks = TelecomCallbacks(session, context.mainExecutor)
    try {
        context.getSystemService(TelecomManager::class.java)
            .addCall(attributes, context.mainExecutor, callbacks, callbacks, callbacks)
    } catch (e: RuntimeException) {
        callbacks.refused(e)
    }
}

/**
 * What Telecom says about one call. The callbacks only change the state of the session and return:
 * its work runs in its own scope, so Telecom's 5 s limit is always met.
 */
private class TelecomCallbacks(private val session: CallSession, private val mainExecutor: Executor) :
    OutcomeReceiver<CallControl, CallException>, CallControlCallback, CallEventCallback {

    /** As last reported; Telecom only switches to an endpoint of its own. */
    private var endpoints: List<CallEndpoint> = emptyList()

    // Telecom calls these two on a binder thread. All the others come through the executor.
    override fun onResult(control: CallControl) = mainExecutor.execute {
        Log.i(CALL_TAG, "accepted by Telecom")
        session.attachTelecom(PlatformCallHandle(control, mainExecutor) { id -> endpoints.find { it.routeId == id } })
    }

    override fun onError(error: CallException) = mainExecutor.execute { refused(error) }

    fun refused(error: RuntimeException) {
        // The message can name the caller, so only the type is logged.
        Log.w(CALL_TAG, "Telecom refused the call: ${error.describe()}")
        session.fail()
    }

    override fun onAnswer(videoState: Int, wasCompleted: Consumer<Boolean>) {
        session.onTelecomAnswer()
        wasCompleted.accept(true)
    }

    override fun onDisconnect(cause: DisconnectCause, wasCompleted: Consumer<Boolean>) {
        session.onTelecomDisconnect()
        wasCompleted.accept(true)
    }

    override fun onSetActive(wasCompleted: Consumer<Boolean>) {
        session.onTelecomHeld(false)
        wasCompleted.accept(true)
    }

    override fun onSetInactive(wasCompleted: Consumer<Boolean>) {
        session.onTelecomHeld(true)
        wasCompleted.accept(true)
    }

    override fun onMuteStateChanged(isMuted: Boolean) = session.onTelecomMuted(isMuted)

    override fun onAvailableCallEndpointsChanged(available: List<CallEndpoint>) {
        // They come in no particular order.
        endpoints = available.sortedWith(compareBy({ it.endpointType }, { it.endpointName.toString() }))
        session.onRoutesChanged(endpoints.map { it.toAudioRoute() })
    }

    override fun onCallEndpointChanged(endpoint: CallEndpoint) = session.onCurrentRouteChanged(endpoint.toAudioRoute())

    // The account does not offer streaming, and no other app sends events to this one.
    override fun onCallStreamingStarted(wasCompleted: Consumer<Boolean>) = wasCompleted.accept(false)
    override fun onCallStreamingFailed(reason: Int) = Unit
    override fun onEvent(event: String, extras: Bundle) = Unit
}

private class PlatformCallHandle(
    private val control: CallControl,
    private val executor: Executor,
    private val endpoint: (routeId: String) -> CallEndpoint?,
) : TelecomCallHandle {
    override val telecomId: String = control.callId.uuid.toString()

    override suspend fun answer() = request { control.answer(CallAttributes.AUDIO_CALL, executor, it) }
    override suspend fun setActive() = request { control.setActive(executor, it) }
    override suspend fun setInactive() = request { control.setInactive(executor, it) }
    override suspend fun disconnect(cause: Int) = request { control.disconnect(DisconnectCause(cause), executor, it) }
    override suspend fun setMuted(muted: Boolean) = request { control.requestMuteState(muted, executor, it) }

    override suspend fun requestRoute(routeId: String): Boolean {
        val target = endpoint(routeId) ?: return false
        return request { control.requestCallEndpointChange(target, executor, it) }
    }

    private suspend fun request(send: (OutcomeReceiver<Void?, CallException>) -> Unit): Boolean = try {
        suspendCancellableCoroutine<Void?> { send(it.asOutcomeReceiver()) }
        true
    } catch (e: CallException) {
        Log.w(CALL_TAG, "Telecom refused a request: ${e.describe()}")
        false
    }
}

private fun RuntimeException.describe() = if (this is CallException) "code=$code" else javaClass.simpleName

private val CallEndpoint.routeId get() = identifier.toString()

private fun CallEndpoint.toAudioRoute() = AudioRoute(
    id = routeId,
    name = endpointName.toString(),
    type = when (endpointType) {
        CallEndpoint.TYPE_EARPIECE -> AudioRouteType.EARPIECE
        CallEndpoint.TYPE_SPEAKER -> AudioRouteType.SPEAKER
        CallEndpoint.TYPE_BLUETOOTH -> AudioRouteType.BLUETOOTH
        CallEndpoint.TYPE_WIRED_HEADSET -> AudioRouteType.WIRED_HEADSET
        CallEndpoint.TYPE_STREAMING -> AudioRouteType.STREAMING
        else -> AudioRouteType.UNKNOWN
    },
)
