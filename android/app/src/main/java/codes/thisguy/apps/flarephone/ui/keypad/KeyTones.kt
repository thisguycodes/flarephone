package codes.thisguy.apps.flarephone.ui.keypad

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * The tone of each key, for as long as it is held. The volume follows the system's dial pad tones,
 * silent mode included, and so does the switch in Settings > Sound > Dial pad tones.
 */
internal class KeyTones(private val context: Context) {
    // ToneGenerator throws RuntimeException when the audio track cannot be initialised.
    private val generator = try {
        ToneGenerator(AudioManager.STREAM_DTMF, VOLUME)
    } catch (e: RuntimeException) {
        null
    }

    fun start(key: Char) {
        val enabled = Settings.System.getInt(context.contentResolver, Settings.System.DTMF_TONE_WHEN_DIALING, 1) == 1
        if (enabled) generator?.startTone(TONES.getValue(key))
    }

    fun stop() {
        generator?.stopTone()
    }

    fun release() {
        generator?.release()
    }

    private companion object {
        /** Of 100; what Android's own dial pad uses. */
        const val VOLUME = 80
        val TONES = mapOf(
            '0' to ToneGenerator.TONE_DTMF_0, '1' to ToneGenerator.TONE_DTMF_1,
            '2' to ToneGenerator.TONE_DTMF_2, '3' to ToneGenerator.TONE_DTMF_3,
            '4' to ToneGenerator.TONE_DTMF_4, '5' to ToneGenerator.TONE_DTMF_5,
            '6' to ToneGenerator.TONE_DTMF_6, '7' to ToneGenerator.TONE_DTMF_7,
            '8' to ToneGenerator.TONE_DTMF_8, '9' to ToneGenerator.TONE_DTMF_9,
            '*' to ToneGenerator.TONE_DTMF_S, '#' to ToneGenerator.TONE_DTMF_P,
        )
    }
}

@Composable
internal fun rememberKeyTones(): KeyTones {
    val context = LocalContext.current
    val tones = remember { KeyTones(context) }
    DisposableEffect(tones) { onDispose { tones.release() } }
    return tones
}
