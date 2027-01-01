package codes.thisguy.apps.flarephone

import android.content.Context
import android.content.Intent

/** Intents shared between packages. Activities live in the `ui` package. */
object AppIntents {
    const val MAIN_ACTIVITY = "codes.thisguy.apps.flarephone.ui.MainActivity"
    const val CALL_ACTIVITY = "codes.thisguy.apps.flarephone.ui.call.CallActivity"

    /** Another name of [MAIN_ACTIVITY], which only the system can start. */
    const val PEOPLE_INTERACTION = "codes.thisguy.apps.flarephone.ui.PeopleInteraction"

    const val ACTION_OPEN_CONVERSATION = "codes.thisguy.apps.flarephone.action.OPEN_CONVERSATION"
    const val ACTION_OPEN_RECENTS = "codes.thisguy.apps.flarephone.action.OPEN_RECENTS"
    const val ACTION_GET_KEY = "codes.thisguy.apps.flarephone.action.GET_KEY"
    const val EXTRA_CONVERSATION_ID = "conversation_id"
    const val EXTRA_ANSWER_CALL_ID = "answer_call_id"

    /** Full-screen incoming / in-call UI (shown over the lock screen). */
    fun callScreen(context: Context): Intent =
        Intent().setClassName(context, CALL_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** Opens the call screen and answers [callId]. The identifier keeps the PendingIntents of two calls apart. */
    fun answerCall(context: Context, callId: String): Intent =
        callScreen(context).setIdentifier(callId).putExtra(EXTRA_ANSWER_CALL_ID, callId)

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
