package codes.thisguy.apps.flarephone.backend

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import codes.thisguy.apps.flarephone.appContainer

/**
 * Scripts an incoming call from adb, also when the app is not running:
 *
 *     adb shell am broadcast -n codes.thisguy.apps.flarephone.mock/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver \
 *         --es number +12025550123
 *
 * Android lets a background app start the call service for a high-priority FCM push, not for this
 * broadcast. To get the same allowance, run this first:
 *
 *     adb shell cmd deviceidle tempwhitelist -d 10000 codes.thisguy.apps.flarephone.mock
 *
 * Needs the one-time setup in the app: sign in (any credentials) and complete the setup checklist.
 * Without it the call goes the way of every refused call; while signed out it is ignored.
 */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val number = intent.getStringExtra("number") ?: return
        (context.appContainer.backend as IncomingCallSimulator).simulateIncomingCall(number)
    }
}
