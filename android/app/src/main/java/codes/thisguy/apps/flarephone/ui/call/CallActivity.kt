package codes.thisguy.apps.flarephone.ui.call

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.telecom.AnswerSource
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Full-screen incoming-call and in-call UI, shown over the lock screen (see the manifest). It renders
 * [CallManager.call] and finishes itself when that becomes null.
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
                val call by callManager.call.collectAsStateWithLifecycle()
                call?.let { current ->
                    CallScreen(
                        call = current,
                        actions = CallActions(
                            onAnswer = { callManager.answer(current.callId, AnswerSource.SCREEN) },
                            onDecline = callManager::decline,
                            onHangup = callManager::hangup,
                            onMute = callManager::setMuted,
                            onHold = callManager::setHeld,
                            onSelectRoute = callManager::selectRoute,
                            onDtmf = callManager::sendDtmf,
                        ),
                    )
                }
            }
        }

        lifecycleScope.launch {
            callManager.call.first { it == null }
            finishAndRemoveTask()
        }
        lifecycleScope.launch { callManager.call.collect { onCallChanged(it) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerFrom(intent)
    }

    override fun onResume() {
        super.onResume()
        callManager.setCallScreenResumed(true)
    }

    override fun onPause() {
        callManager.setCallScreenResumed(false)
        super.onPause()
    }

    private fun answerFrom(intent: Intent) {
        intent.getStringExtra(AppIntents.EXTRA_ANSWER_CALL_ID)
            ?.let { callManager.answer(it, AnswerSource.NOTIFICATION) }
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
        const val MAX_PROXIMITY_LOCK_MS = 4 * 60 * 60 * 1000L
    }
}
