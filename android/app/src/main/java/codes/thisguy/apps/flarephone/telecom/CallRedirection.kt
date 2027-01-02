package codes.thisguy.apps.flarephone.telecom

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.telecom.CallRedirectionService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionState

/**
 * Android asks here about each call dialled in the phone's own Phone app, except emergency calls. It cancels a call that is
 * not answered for within 5 s, too little for the user to choose. So this cancels the call itself and goes on in a screen of
 * the app. Whenever Flarephone could not place the call, or something fails, the call goes on as if the app were not there.
 */
class CallRedirection : CallRedirectionService() {
    override fun onPlaceCall(handle: Uri, originalHandle: Uri, initialPhoneAccount: PhoneAccountHandle, allowInteractiveResponse: Boolean) {
        val taken = try {
            // Before the answer: Android lets the app open a screen only until then.
            screenFor(originalHandle, initialPhoneAccount, allowInteractiveResponse)?.also(::startActivity) != null
        } catch (e: RuntimeException) {
            Log.w(CALL_TAG, "call left to the SIM: ${e.javaClass.simpleName}")
            false
        }
        if (taken) cancelCall() else placeCallUnmodified()
    }

    /** Android calls the one above, which has the number as it was dialled. */
    override fun onPlaceCall(handle: Uri, initialPhoneAccount: PhoneAccountHandle, allowInteractiveResponse: Boolean) =
        placeCallUnmodified()

    /** Null if the call stays with the SIM. */
    private fun screenFor(dialled: Uri, sim: PhoneAccountHandle, mayAsk: Boolean): Intent? {
        val decided = numberForSim == dialled.schemeSpecificPart
        numberForSim = null
        if (decided || dialled.scheme != "tel") return null

        val container = appContainer
        val session = container.session.state.value as? SessionState.LoggedIn ?: return null
        if (session.line == null) return null
        val setup = container.callingSetup
        if (!setup.isReady() || !setup.isOfferedInPhoneApp() || container.callManager.active != null) return null
        // The app's screens, without which there is no microphone, would stay behind the lock screen.
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        // The same, and nobody would see the question. The lock can come later than that, or not at all.
        if (!getSystemService(PowerManager::class.java).isInteractive) return null
        // It was dialled for the SIM, so it is read as Telecom does, in the country of the network and not of the line. Telecom's
        // own "handle" would not do: it makes numbers of short codes, too. Those have no "+" here, and cannot be called.
        val country = getSystemService(TelephonyManager::class.java).networkCountryIso
        val number = PhoneNumbers.dialable(dialled.schemeSpecificPart, country)?.takeIf { it.startsWith('+') } ?: return null
        return when {
            session.alwaysFlarephone -> AppIntents.placeCall(this, number)
            mayAsk -> AppIntents.chooseCall(this, number, dialled, sim)
            else -> null
        }
    }

    companion object {
        /** The user has chosen the SIM for this number: the next question of Android is about that very call. Main thread only. */
        private var numberForSim: String? = null

        /** Places a call again that was cancelled for the question, as it was [dialled]. [CallingSetup.isOfferedInPhoneApp] has seen the permission. */
        @SuppressLint("MissingPermission")
        fun callWithSim(context: Context, dialled: Uri, sim: PhoneAccountHandle) {
            numberForSim = dialled.schemeSpecificPart
            val extras = Bundle().apply { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim) }
            context.getSystemService(TelecomManager::class.java).placeCall(dialled, extras)
        }
    }
}
