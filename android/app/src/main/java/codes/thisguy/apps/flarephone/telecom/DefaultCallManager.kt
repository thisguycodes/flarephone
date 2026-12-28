package codes.thisguy.apps.flarephone.telecom

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.telecom.CallsManager
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.media.MediaEngineFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [CallManager] backed by [CallController] (logic) and [CallService] (Telecom, notification,
 * microphone). All call state lives on the main thread; calls from other threads are posted to it.
 */
class DefaultCallManager(
    context: Context,
    appScope: CoroutineScope,
    backend: BackendApi,
    mediaEngineFactory: MediaEngineFactory,
    callLog: CallLogRepository,
    private val callingSetup: CallingSetup,
    notifications: AppNotifications,
) : CallManager, CallHost {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val controller = CallController(
        scope = CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate),
        backend = backend,
        mediaEngineFactory = mediaEngineFactory,
        callLog = callLog,
        notifications = notifications,
        host = this,
    )

    override val call: StateFlow<CallUiState?> = controller.call

    internal val callsManager = CallsManager(appContext)

    /** Set by [CallService] while it runs. Main thread only. */
    internal var service: CallService? = null

    private val callScreenResumed = MutableStateFlow(false)

    internal val activeSession: CallSession? get() = controller.activeSession

    @SuppressLint("MissingPermission") // MANAGE_OWN_CALLS is a normal, manifest-only permission.
    override fun register() = callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)

    override fun placeCall(lineId: String, number: String, displayName: String?) = onMain {
        controller.placeCall(lineId, number.trim(), displayName)
    }

    override fun onIncomingCallPush(push: PushPayload.IncomingCall) = onMain { controller.onIncomingCallPush(push) }
    override fun answer(callId: String, source: AnswerSource) = onMain {
        if (controller.answer(callId)) Log.i(CALL_TAG, "answered from ${source.name.lowercase()}")
    }
    override fun decline() = onMain { controller.decline() }
    override fun hangup() = onMain { controller.hangup() }
    override fun setMuted(muted: Boolean) = onMain { controller.setMuted(muted) }
    override fun setHeld(held: Boolean) = onMain { controller.setHeld(held) }
    override fun selectRoute(routeId: String) = onMain { controller.selectRoute(routeId) }
    override fun sendDtmf(digits: String) = onMain { controller.sendDtmf(digits) }

    override fun setCallScreenResumed(resumed: Boolean) = onMain {
        if (resumed) Log.i(CALL_TAG, "call screen resumed")
        callScreenResumed.value = resumed
    }

    override suspend fun endCall() = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(END_CALL_TIMEOUT_MS) { controller.endCall() }
        Unit
    }

    override fun isReady(): Boolean {
        val ready = callingSetup.isReady()
        if (!ready) Log.w(CALL_TAG, "calling setup incomplete")
        return ready
    }

    override fun startCallService(): Boolean = try {
        appContext.startForegroundService(Intent(appContext, CallService::class.java))
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        // E.g. the FCM priority was downgraded.
        Log.w(CALL_TAG, "call service start refused")
        false
    }

    override fun showCallScreen() {
        Log.i(CALL_TAG, "answered from telecom")
        appContext.startActivity(AppIntents.callScreen(appContext))
    }

    override suspend fun enterMicrophone(): Boolean {
        callScreenResumed.first { it }
        return service?.enterMicrophone() == true
    }

    override fun playDtmfTone(digit: Char) {
        service?.playDtmf(digit)
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private companion object {
        const val END_CALL_TIMEOUT_MS = 10_000L
    }
}
