package codes.thisguy.apps.flarephone.telecom

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.appContainer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Keeps the app in the foreground during a call: it owns the CallStyle notification and the
 * ringback tone, registers the call with Telecom, and stops when the call has ended.
 *
 * It starts with the type phoneCall. The type microphone is added by [enterMicrophone] while the
 * call screen is resumed; from then on the microphone and audio playback also work in the background.
 */
class CallService : LifecycleService() {
    private lateinit var container: AppContainer
    private lateinit var notifications: CallNotifications
    private val tones = CallTones()

    /** The call this service was last started for. */
    private var session: CallSession? = null
    private var presenting: Job? = null

    /** Whether [session] has the microphone. */
    private var microphone = false
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        notifications = CallNotifications(this).also { it.ensureChannels() }
        container = appContainer
        container.callHost.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        val active = container.callManager.active
        if (active !== session) microphone = false
        try {
            // Must happen on every start, call or not: startForegroundService() arms a timeout.
            goForeground(active?.state?.value)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(CALL_TAG, "call service refused in the foreground")
            active?.fail()
        }
        when (container.callManager.active) {
            null -> shutdown()
            session -> Unit
            else -> host(checkNotNull(active))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        tones.release()
        container.callHost.service = null
        // Does nothing unless the service is destroyed under a live call.
        session?.fail()
    }

    /** Only succeeds while an activity of the app is visible. False if Android refuses. */
    fun enterMicrophone(): Boolean {
        val call = session?.state?.value ?: return false
        microphone = true
        try {
            render(call)
        } catch (e: RuntimeException) { // SecurityException or ForegroundServiceStartNotAllowedException
            microphone = false
            Log.w(CALL_TAG, "microphone foreground refused: ${e.javaClass.simpleName}")
            return false
        }
        Log.i(CALL_TAG, "microphone foreground ok")
        return true
    }

    private fun host(new: CallSession) {
        session = new
        presenting?.cancel()
        presenting = lifecycleScope.launch { present(new) }
        addToTelecom(this, new)
    }

    private suspend fun present(session: CallSession) {
        // Only what the notification and the ringback depend on, so route changes do not repost.
        session.state.distinctUntilChangedBy { Triple(it.phase, it.muted, it.held) }.collect { call ->
            Log.i(CALL_TAG, "phase=${call.phase} endReason=${call.endReason}")
            when (call.phase) {
                // onStartCommand has posted the ringing notification. It must not be posted again: Android
                // mutes a second alert within a second, and that also stops the ring that is playing.
                CallPhase.RINGING -> Unit
                CallPhase.ENDED -> shutdown()
                else -> render(call)
            }
        }
    }

    private fun render(call: CallUiState) {
        goForeground(call)
        tones.setRingback(microphone && call.phase == CallPhase.DIALING)
    }

    /** Posts the call notification, or updates it in place. */
    private fun goForeground(call: CallUiState?) = startForeground(
        CallNotifications.NOTIFICATION_ID,
        notifications.build(call),
        if (microphone) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        },
    )

    private fun shutdown() {
        tones.setRingback(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // With the id: a start for the next call may already be on its way.
        stopSelf(lastStartId)
    }
}
