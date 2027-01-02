package codes.thisguy.apps.flarephone.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.provider.PeopleContract
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.numberQueries

/** Where an intent delivered to [MainActivity] should take the user. */
sealed interface IntentDestination : java.io.Serializable {
    /** Dial pad, pre-filled with [number] (may be empty for a bare ACTION_DIAL). */
    data class Dial(val number: String) : IntentDestination
    /**
     * Calls [number] at once. No intent that another app sends by itself may lead here; an app that Android lets use the
     * People Directory can have Android send one.
     */
    data class Call(val number: String) : IntentDestination
    /** "Call back" in the system call log, for the call with this Telecom id. */
    data class CallBack(val telecomId: String) : IntentDestination
    /** Message composer; with no [recipients] the user picks one. */
    data class Compose(val recipients: List<String>, val body: String?) : IntentDestination {
        companion object {
            /** Recipients as a list type that is certain to survive saved instance state. */
            fun saveable(recipients: List<String>, body: String?) = Compose(ArrayList(recipients), body)
        }
    }
    data class Conversation(val conversationId: String) : IntentDestination
    data object Recents : IntentDestination
    /** The code for the backup key of another phone. */
    data object GetKey : IntentDestination
    /** The [link] in the code of another phone, scanned in some other app. Never log it. */
    data class SendKey(val link: String) : IntentDestination {
        override fun toString() = "SendKey"
    }
}

object IntentRouter {
    private val SMS_SCHEMES = setOf("sms", "smsto")

    fun parse(intent: Intent): IntentDestination? {
        // Android puts the name here that the activity was started by, and has checked who may use that name.
        val name = intent.component?.className
        if (name == AppIntents.PEOPLE_INTERACTION || name == AppIntents.PLACE_CALL) {
            // Opened again from the recent apps, the activity gets the same intent. That must not call again.
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
            if (name == AppIntents.PEOPLE_INTERACTION) return peopleInteraction(intent)
            return intent.data?.schemeSpecificPart?.let(IntentDestination::Call)
        }
        return parse(
            action = intent.action,
            data = intent.dataString,
            conversationId = intent.getStringExtra(AppIntents.EXTRA_CONVERSATION_ID),
            bodyExtra = intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT),
            telecomId = intent.getStringExtra(TelecomManager.EXTRA_UUID),
        )
    }

    /** From a contact card, with one query of one number. */
    @SuppressLint("InlinedApi")
    private fun peopleInteraction(intent: Intent): IntentDestination? {
        val number = intent.getBundleExtra(PeopleContract.Intents.EXTRA_PEOPLE_QUERY_ARGS)?.numberQueries()?.firstOrNull()?.number
            ?: return null
        return when (intent.getStringExtra(PeopleContract.Intents.EXTRA_PEOPLE_INTERACTION_TYPE)) {
            PeopleContract.Intents.PEOPLE_INTERACTION_TYPE_VOICE -> IntentDestination.Call(number)
            PeopleContract.Intents.PEOPLE_INTERACTION_TYPE_MESSAGE -> IntentDestination.Compose.saveable(listOf(number), null)
            else -> null
        }
    }

    /**
     * [data] is the raw intent URI; `tel:`, `sms:` and `smsto:` are opaque
     * URIs, so they are split by hand instead of by [Uri].
     */
    @SuppressLint("InlinedApi")
    fun parse(
        action: String?,
        data: String?,
        conversationId: String?,
        bodyExtra: String?,
        telecomId: String? = null,
    ): IntentDestination? {
        val scheme = data?.substringBefore(':', "")?.lowercase()
        val rest = data?.substringAfter(':', "").orEmpty()
        return when (action) {
            AppIntents.ACTION_OPEN_CONVERSATION ->
                conversationId?.takeIf { it.isNotBlank() }?.let(IntentDestination::Conversation)
            TelecomManager.ACTION_CALL_BACK -> telecomId?.let(IntentDestination::CallBack) ?: IntentDestination.Dial("")
            AppIntents.ACTION_OPEN_RECENTS -> IntentDestination.Recents
            AppIntents.ACTION_GET_KEY -> IntentDestination.GetKey
            Intent.ACTION_DIAL -> when (scheme) {
                null, "" -> IntentDestination.Dial("")
                "tel" -> IntentDestination.Dial(telNumber(rest))
                else -> null
            }
            Intent.ACTION_VIEW, Intent.ACTION_SENDTO -> when (scheme) {
                "tel" -> if (action == Intent.ACTION_VIEW) IntentDestination.Dial(telNumber(rest)) else null
                in SMS_SCHEMES -> compose(rest, bodyExtra)
                "https" -> if (action == Intent.ACTION_VIEW && data.substringBefore('#') + "#" == PairingCode.ADDRESS) IntentDestination.SendKey(data) else null
                else -> null
            }
            else -> null
        }
    }

    /** RFC 3966: percent-decodes, drops `;params` and post-dial digits, keeps only dialable characters. */
    private fun telNumber(rest: String): String =
        PhoneNumbers.withoutPostDial(Uri.decode(rest.removePrefix("//").substringBefore('?'))).filter(::isDialable)

    private fun compose(rest: String, bodyExtra: String?): IntentDestination.Compose {
        val recipients = Uri.decode(rest.removePrefix("//").substringBefore('?'))
            .split(',', ';')
            .map { it.filter(::isDialable) }
            .filter { it.isNotEmpty() }
            .distinct()
        val queryBody = rest.substringAfter('?', "")
            .split('&')
            .firstOrNull { it.startsWith("body=", ignoreCase = true) }
            ?.let { Uri.decode(it.substring(5)) }
        return IntentDestination.Compose.saveable(recipients, (queryBody ?: bodyExtra)?.takeIf { it.isNotEmpty() })
    }

    private fun isDialable(c: Char) = c.isDigit() || c == '+' || c == '*' || c == '#'
}
