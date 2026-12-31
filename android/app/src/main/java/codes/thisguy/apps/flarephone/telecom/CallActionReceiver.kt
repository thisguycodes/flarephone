package codes.thisguy.apps.flarephone.telecom

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import codes.thisguy.apps.flarephone.appContainer

/** Decline / Hang up buttons of the call notification (Answer opens the call screen). Not exported. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val call = context.appContainer.callManager.active ?: return
        when (intent.action) {
            // The button of a ringing call; it can be pressed just after the call was answered.
            ACTION_DECLINE -> if (call.state.value.phase == CallPhase.RINGING) call.hangup()
            ACTION_HANGUP -> call.hangup()
        }
    }

    companion object {
        const val ACTION_DECLINE = "codes.thisguy.apps.flarephone.action.CALL_DECLINE"
        const val ACTION_HANGUP = "codes.thisguy.apps.flarephone.action.CALL_HANGUP"
    }
}
