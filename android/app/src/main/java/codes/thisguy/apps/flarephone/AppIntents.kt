package codes.thisguy.apps.flarephone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

/** Intents shared between packages. Activities live in the `ui` package. */
object AppIntents {
    const val MAIN_ACTIVITY = "codes.thisguy.apps.flarephone.ui.MainActivity"
    const val CALL_ACTIVITY = "codes.thisguy.apps.flarephone.ui.call.CallActivity"

    /** Another name of [MAIN_ACTIVITY], which only the system can start. */
    const val PEOPLE_INTERACTION = "codes.thisguy.apps.flarephone.ui.PeopleInteraction"

    /** Another name of [MAIN_ACTIVITY], which only this app can start. */
    const val PLACE_CALL = "codes.thisguy.apps.flarephone.ui.PlaceCall"
    const val CALL_CHOICE_ACTIVITY = "codes.thisguy.apps.flarephone.ui.call.CallChoiceActivity"

    const val ACTION_OPEN_CONVERSATION = "codes.thisguy.apps.flarephone.action.OPEN_CONVERSATION"
    const val ACTION_OPEN_RECENTS = "codes.thisguy.apps.flarephone.action.OPEN_RECENTS"
    const val ACTION_GET_KEY = "codes.thisguy.apps.flarephone.action.GET_KEY"
    const val EXTRA_CONVERSATION_ID = "conversation_id"
    const val EXTRA_ANSWER_CALL_ID = "answer_call_id"
    const val EXTRA_DIALLED = "dialled"

    /** Full-screen incoming / in-call UI (shown over the lock screen). */
    fun callScreen(context: Context): Intent =
        Intent().setClassName(context, CALL_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** Opens the call screen and answers [callId]. The identifier keeps the PendingIntents of two calls apart. */
    fun answerCall(context: Context, callId: String): Intent =
        callScreen(context).setIdentifier(callId).putExtra(EXTRA_ANSWER_CALL_ID, callId)

    /** Calls [number] with Flarephone, as if the user had pressed the call button. */
    fun placeCall(context: Context, number: String): Intent =
        Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null))
            .setClassName(context, PLACE_CALL)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** Asks how to call [number]. With the SIM it is called as it was [dialled], with the [sim] that the Phone app has chosen. Takes the place of an earlier question. */
    fun chooseCall(context: Context, number: String, dialled: Uri, sim: PhoneAccountHandle): Intent =
        Intent().setClassName(context, CALL_CHOICE_ACTIVITY)
            .setData(Uri.fromParts("tel", number, null))
            .putExtra(EXTRA_DIALLED, dialled)
            .putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    /** As from the launcher. */
    fun openApp(context: Context): Intent =
        Intent(Intent.ACTION_MAIN)
            .setClassName(context, MAIN_ACTIVITY)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun openConversation(context: Context, conversationId: String): Intent =
        Intent(ACTION_OPEN_CONVERSATION)
            .setClassName(context, MAIN_ACTIVITY)
            .putExtra(EXTRA_CONVERSATION_ID, conversationId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun openRecents(context: Context): Intent =
        Intent(ACTION_OPEN_RECENTS)
            .setClassName(context, MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** Shows the code with which another phone hands over its backup key. */
    fun getKey(context: Context): Intent =
        Intent(ACTION_GET_KEY)
            .setClassName(context, MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}
