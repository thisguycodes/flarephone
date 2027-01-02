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
 * With `--es text Hello` it is a text from that number instead.
 *
 * Needs the one-time setup in the app: sign in and allow the microphone and notifications.
 * Without it the call goes the way of every refused call; while signed out it is ignored.
 */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val number = intent.getStringExtra("number") ?: return
        val backend = context.appContainer.backend as FakeBackendApi
        val text = intent.getStringExtra("text") ?: return backend.simulateIncomingCall(number).let {}
        backend.simulateIncomingMessage(FakeBackendApi.LINES.first().id, listOf(number), text)
    }
}
