package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState

/** The single gate for calls: while it is closed none is placed and incoming ones are declined. */
class CallingSetup(context: Context, private val session: SessionRepository) {
    private val context = context.applicationContext

    /** Signed in, and the user has allowed what a call needs. */
    fun isReady(): Boolean = session.state.value.let { it is SessionState.LoggedIn && !it.signInAgain } &&
        granted(Manifest.permission.RECORD_AUDIO) && granted(Manifest.permission.POST_NOTIFICATIONS)

    /** Emergency numbers belong to the phone's own dialer; the backend cannot reach those services. */
    fun isEmergencyNumber(number: String): Boolean =
        // Without this feature the platform knows no emergency numbers and the query throws.
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) &&
            context.getSystemService(TelephonyManager::class.java)
                .isEmergencyNumber(PhoneNumberUtils.stripSeparators(number))

    /**
     * For an [isEmergencyNumber] only. Telecom does not place such a call for an app like this one: it opens
     * the phone's own dialer with the number filled in, also from a work profile. False if the user has
     * refused the permission.
     */
    @SuppressLint("MissingPermission")
    fun openEmergencyDialer(number: String): Boolean {
        val allowed = granted(Manifest.permission.CALL_PHONE)
        if (allowed) context.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), Bundle())
        return allowed
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
