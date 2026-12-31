package codes.thisguy.apps.flarephone.ui.keypad

import android.content.Context
import android.media.ToneGenerator
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowToneGenerator

@RunWith(RobolectricTestRunner::class)
class KeyTonesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tones = KeyTones(context)

    @After
    fun tearDown() = ShadowToneGenerator.reset()

    @Test
    fun `every key has its tone`() {
        "0123456789*#".forEach { tones.start(it) }
        assertEquals((ToneGenerator.TONE_DTMF_0..ToneGenerator.TONE_DTMF_P).toList(), played())
    }

    @Test
    fun `silent when dial pad tones are off in Settings`() {
        Settings.System.putInt(context.contentResolver, Settings.System.DTMF_TONE_WHEN_DIALING, 0)
        tones.start('5')
        assertEquals(emptyList<Int>(), played())
    }

    private fun played() = ShadowToneGenerator.getPlayedTones().map { it.type() }
}
