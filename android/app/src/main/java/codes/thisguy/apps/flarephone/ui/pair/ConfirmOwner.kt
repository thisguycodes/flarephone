package codes.thisguy.apps.flarephone.ui.pair

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import codes.thisguy.apps.flarephone.R
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Has Android ask for the fingerprint, the face or the screen lock. A phone without a screen lock has nothing to ask for. */
suspend fun confirmOwner(context: Context): Boolean {
    if (!context.getSystemService(KeyguardManager::class.java).isDeviceSecure) return true
    return suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        BiometricPrompt.Builder(context)
            .setTitle(context.getString(R.string.send_history))
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(
                cancellation, context.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = continuation.resume(true)

                    // Also when the user closes it or leaves the app. Android itself says what is wrong.
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = continuation.resume(false)
                },
            )
    }
}
