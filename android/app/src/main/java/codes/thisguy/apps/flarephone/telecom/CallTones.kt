package codes.thisguy.apps.flarephone.telecom

import android.media.AudioManager
import android.media.ToneGenerator

/** Local ringback and DTMF feedback tones on the voice-call stream. Main thread only. */
internal class CallTones {
    private var generator: ToneGenerator? = null
    private var ringback = false

    fun setRingback(on: Boolean) {
        if (on == ringback) return
        ringback = on
        if (on) generator()?.startTone(ToneGenerator.TONE_SUP_RINGTONE) else generator?.stopTone()
    }

    fun playDtmf(digit: Char) {
        val tone = DTMF_TONES[digit] ?: return
        generator()?.startTone(tone, DTMF_TONE_MS)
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
        const val DTMF_TONE_MS = 150
        val DTMF_TONES = mapOf(
            '0' to ToneGenerator.TONE_DTMF_0, '1' to ToneGenerator.TONE_DTMF_1,
            '2' to ToneGenerator.TONE_DTMF_2, '3' to ToneGenerator.TONE_DTMF_3,
            '4' to ToneGenerator.TONE_DTMF_4, '5' to ToneGenerator.TONE_DTMF_5,
            '6' to ToneGenerator.TONE_DTMF_6, '7' to ToneGenerator.TONE_DTMF_7,
            '8' to ToneGenerator.TONE_DTMF_8, '9' to ToneGenerator.TONE_DTMF_9,
            '*' to ToneGenerator.TONE_DTMF_S, '#' to ToneGenerator.TONE_DTMF_P,
        )
    }
}
