package codes.thisguy.apps.flarephone.ui.pair

import android.app.Application
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBiometricPrompt

@RunWith(RobolectricTestRunner::class)
class ConfirmOwnerTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    private fun ask() = CoroutineScope(Dispatchers.Main.immediate).async { confirmOwner(app) }

    @Test
    fun `a phone without a screen lock is not asked`() {
        assertEquals(true, ask().getCompleted())
    }

    @Test
    fun `with one only the right answer counts`() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        for ((expected, answer) in listOf(
            true to { ShadowBiometricPrompt.authenticateCurrentSessionSuccessfully() },
            false to { ShadowBiometricPrompt.authenticateCurrentSessionWithError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "") },
        )) {
            val asked = ask()
            // A finger that does not fit: Android asks on.
            ShadowBiometricPrompt.failCurrentSessionOnce()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(asked.isCompleted)
            answer()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(expected, asked.getCompleted())
        }
    }
}
