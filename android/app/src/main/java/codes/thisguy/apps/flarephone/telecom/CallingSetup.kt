package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the user has to allow before the app can handle calls. */
data class SetupStatus(val microphone: Boolean, val notifications: Boolean) {
    val ready: Boolean get() = microphone && notifications
}

/** The single gate for calls: without complete setup none is placed and incoming ones are declined. */
class CallingSetup(context: Context, private val session: SessionRepository) {
    private val context = context.applicationContext

    private val _status = MutableStateFlow(readStatus())
    val status: StateFlow<SetupStatus> = _status.asStateFlow()

    /** Re-reads the permissions. Called when the app resumes; call it after a permission result as well. */
    fun refresh() {
        _status.value = readStatus()
    }

    /** Whether calls are possible right now: signed in and everything allowed. */
    fun isReady(): Boolean {
        refresh()
        return session.state.value is SessionState.LoggedIn && status.value.ready
    }

    /** Emergency numbers belong to the phone's own dialer; the backend cannot reach those services. */
    fun isEmergencyNumber(number: String): Boolean =
        // Without this feature the platform knows no emergency numbers and the query throws.
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) &&
            context.getSystemService(TelephonyManager::class.java)
                .isEmergencyNumber(PhoneNumberUtils.stripSeparators(number))

    /** The phone's own dialer with [number] filled in, or null if the device has none. */
    fun emergencyDialer(number: String): Intent? =
        context.getSystemService(TelecomManager::class.java).systemDialerPackage?.let { dialer ->
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).setPackage(dialer)
        }

    private fun readStatus() = SetupStatus(
        microphone = granted(Manifest.permission.RECORD_AUDIO),
        notifications = granted(Manifest.permission.POST_NOTIFICATIONS),
    )

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
