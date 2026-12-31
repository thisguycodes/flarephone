package codes.thisguy.apps.flarephone.ui.call

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.telecom.CALL_TAG
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Full-screen incoming-call and in-call UI, shown over the lock screen (see the manifest). It renders
 * [CallManager.current] and finishes itself soon after that call has ended.
 *
 * Every call needs it: Android gives the app the microphone only while this screen is resumed. The
 * Answer button of the notification therefore opens it with [AppIntents.answerCall].
 */
class CallActivity : ComponentActivity() {
    private lateinit var callManager: CallManager
    private var proximityLock: PowerManager.WakeLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        callManager = appContainer.callManager
        // A recreated activity gets its original intent again.
        if (savedInstanceState == null) answerFrom(intent)

        setContent {
            FlarephoneTheme {
                val current by callManager.current.collectAsStateWithLifecycle()
                current?.let { session ->
                    val call by session.state.collectAsStateWithLifecycle()
                    CallScreen(
                        call = call,
                        actions = CallActions(
                            onAnswer = { if (session.answer()) Log.i(CALL_TAG, "answered from screen") },
                            onHangup = session::hangup,
                            onMute = session::setMuted,
                            onHold = session::setHeld,
                            onSelectRoute = session::selectRoute,
                            onDtmf = session::sendDtmf,
                        ),
                    )
                }
            }
        }

        lifecycleScope.launch {
            callManager.call.collectLatest { call ->
                onCallChanged(call)
                if (call == null || call.phase == CallPhase.ENDED) {
                    if (call != null) delay(ENDED_LINGER_MS)
                    finishAndRemoveTask()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerFrom(intent)
    }

    override fun onResume() {
        super.onResume()
        Log.i(CALL_TAG, "call screen resumed")
        appContainer.callHost.callScreenResumed.value = true
    }

    override fun onPause() {
        appContainer.callHost.callScreenResumed.value = false
        super.onPause()
    }

    private fun answerFrom(intent: Intent) {
        val callId = intent.getStringExtra(AppIntents.EXTRA_ANSWER_CALL_ID) ?: return
        if (callManager.answer(callId)) Log.i(CALL_TAG, "answered from notification")
    }

    override fun onDestroy() {
        releaseProximityLock()
        super.onDestroy()
    }

    private fun onCallChanged(call: CallUiState?) {
        // Ringing may outlast the display timeout; an established call follows the normal timeout.
        if (call?.phase == CallPhase.RINGING) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        updateProximityLock(call)
    }

    private fun updateProximityLock(call: CallUiState?) {
        if (!usesProximitySensor(call)) return releaseProximityLock()
        val lock = proximityLock ?: run {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "flarephone:proximity")
                .apply { setReferenceCounted(false) }
                .also { proximityLock = it }
        }
        if (!lock.isHeld) lock.acquire(MAX_PROXIMITY_LOCK_MS)
    }

    private fun releaseProximityLock() {
        proximityLock?.takeIf { it.isHeld }?.release()
    }

    private companion object {
        /** How long the screen shows why the call ended. */
        const val ENDED_LINGER_MS = 2_000L
        const val MAX_PROXIMITY_LOCK_MS = 4 * 60 * 60 * 1000L
    }
}
