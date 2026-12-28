package com.example.flarephone.telecom

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.flarephone.appContainer

/** Decline / Hang up buttons of the call notification (Answer opens the call screen). Not exported. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val calls = context.appContainer.callManager
        when (intent.action) {
            ACTION_DECLINE -> calls.decline()
            ACTION_HANGUP -> calls.hangup()
        }
    }

    companion object {
        const val ACTION_DECLINE = "com.example.flarephone.action.CALL_DECLINE"
        const val ACTION_HANGUP = "com.example.flarephone.action.CALL_HANGUP"
    }
}
