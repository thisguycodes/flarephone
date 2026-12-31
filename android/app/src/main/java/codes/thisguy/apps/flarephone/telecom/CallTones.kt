package codes.thisguy.apps.flarephone.telecom

import android.media.AudioManager
import android.media.ToneGenerator

/** Ringback on the voice-call stream. Main thread only. */
internal class CallTones {
    private var generator: ToneGenerator? = null
    private var ringback = false

    fun setRingback(on: Boolean) {
        if (on == ringback) return
        ringback = on
        if (on) generator()?.startTone(ToneGenerator.TONE_SUP_RINGTONE) else generator?.stopTone()
    }

    fun release() {
        ringback = false
        generator?.release()
        generator = null
    }

    // ToneGenerator throws RuntimeException when the audio track cannot be initialised.
    private fun generator(): ToneGenerator? = generator ?: try {
        ToneGenerator(AudioManager.STREAM_VOICE_CALL, VOLUME).also { generator = it }
    } catch (e: RuntimeException) {
        null
    }

    private companion object {
        const val VOLUME = 70
    }
}
