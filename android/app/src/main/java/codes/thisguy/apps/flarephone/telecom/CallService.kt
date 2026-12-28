package codes.thisguy.apps.flarephone.telecom

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Foreground service that hosts the Telecom call: it keeps `CallsManager.addCall` suspended in its
 * lifecycleScope for the call's lifetime, owns the CallStyle notification and the ringback tone,
 * and stops when Telecom has released the call.
 *
 * It starts with the type phoneCall. The type microphone is added by [enterMicrophone] while the
 * call screen is resumed; from then on the microphone and audio playback also work in the background.
 */
class CallService : LifecycleService() {
    private lateinit var manager: DefaultCallManager
    private lateinit var notifications: CallNotifications
    private val tones = CallTones()

    /** The latest hosted call. Earlier ones may still be waiting for Telecom to release them. */
    private var hosted: CallSession? = null
    private var hostedCount = 0

    /** Whether [hosted] has the microphone. */
    private var microphone = false
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        notifications = CallNotifications(this).also { it.ensureChannels() }
        manager = appContainer.callManager as DefaultCallManager
        manager.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        val session = manager.activeSession
        if (session !== hosted) microphone = false
        try {
            // Must happen on every start, call or not: startForegroundService() arms a timeout.
            goForeground(session?.state?.value)
            if (session != null && session !== hosted) host(session)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(CALL_TAG, "call service refused in the foreground")
            session?.onTelecomClosed()
        }
        if (hostedCount == 0) shutdown()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        tones.release()
        manager.service = null
        super.onDestroy()
    }

    /** Only succeeds while an activity of the app is visible. False if Android refuses. */
    fun enterMicrophone(): Boolean {
        val call = hosted?.state?.value ?: return false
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

    fun playDtmf(digit: Char) = tones.playDtmf(digit)

    private fun host(session: CallSession) {
        hosted = session
        hostedCount++
        lifecycleScope.launch {
            val presenting = launch { present(session) }
            try {
                hostCall(
                    manager.callsManager, session, getSystemService(AudioManager::class.java),
                    getString(R.string.unknown_caller),
                )
            } finally {
                // Also reached when the service is destroyed under a live call.
                presenting.cancel()
                session.onTelecomClosed()
                if (session === hosted) tones.setRingback(false)
                if (--hostedCount == 0) shutdown()
            }
        }
    }

    private suspend fun present(session: CallSession) {
        // Only what the notification and the ringback depend on, so route changes do not repost.
        session.state.distinctUntilChangedBy { it.phase to it.muted }.collect { call ->
            Log.i(CALL_TAG, "phase=${call.phase} endReason=${call.endReason}")
            // onStartCommand has posted the ringing notification. It must not be posted again: Android
            // mutes a second alert within a second, and that also stops the ring that is playing.
            if (session === hosted && call.phase != CallPhase.RINGING) render(call)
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
        stopForeground(STOP_FOREGROUND_REMOVE)
        // With the id: a start for the next call may already be on its way.
        stopSelf(lastStartId)
    }
}
