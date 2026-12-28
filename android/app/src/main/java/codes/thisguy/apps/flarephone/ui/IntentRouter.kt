package codes.thisguy.apps.flarephone.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import java.net.URLDecoder

/** Where an intent delivered to [MainActivity] should take the user. */
sealed interface IntentDestination : java.io.Serializable {
    /** Dial pad, pre-filled with [number] (may be empty for a bare ACTION_DIAL). */
    data class Dial(val number: String) : IntentDestination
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
}

object IntentRouter {
    private const val ACTION_DIAL = "android.intent.action.DIAL"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val ACTION_SENDTO = "android.intent.action.SENDTO"
    private val SMS_SCHEMES = setOf("sms", "smsto")

    @SuppressLint("InlinedApi") // Before API 36.1 nothing sends the call-back intent.
    fun parse(intent: Intent): IntentDestination? = parse(
        action = intent.action,
        data = intent.dataString,
        conversationId = intent.getStringExtra(AppIntents.EXTRA_CONVERSATION_ID),
        bodyExtra = intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT),
        telecomId = intent.getStringExtra(TelecomManager.EXTRA_UUID),
    )

    /**
     * Pure form of [parse]. [data] is the raw intent URI; `tel:`, `sms:` and `smsto:` are opaque
     * URIs, so they are split by hand instead of through android.net.Uri.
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
            ACTION_DIAL -> when (scheme) {
                null, "" -> IntentDestination.Dial("")
                "tel" -> IntentDestination.Dial(telNumber(rest))
                else -> null
            }
            ACTION_VIEW, ACTION_SENDTO -> when (scheme) {
                "tel" -> if (action == ACTION_VIEW) IntentDestination.Dial(telNumber(rest)) else null
                in SMS_SCHEMES -> compose(rest, bodyExtra)
                else -> null
            }
            else -> null
        }
    }

    /** RFC 3966: percent-decodes, drops `;params` and post-dial digits, keeps only dialable characters. */
    private fun telNumber(rest: String): String =
        PhoneNumbers.withoutPostDial(decode(rest.removePrefix("//").substringBefore('?'))).filter(::isDialable)

    private fun compose(rest: String, bodyExtra: String?): IntentDestination.Compose {
        val recipients = decode(rest.removePrefix("//").substringBefore('?'))
            .split(',', ';')
            .map { it.filter(::isDialable) }
            .filter { it.isNotEmpty() }
            .distinct()
        val queryBody = rest.substringAfter('?', "")
            .split('&')
            .firstOrNull { it.startsWith("body=", ignoreCase = true) }
            ?.let { decode(it.substring(5), plusIsSpace = true) }
        return IntentDestination.Compose.saveable(recipients, (queryBody ?: bodyExtra)?.takeIf { it.isNotEmpty() })
    }

    private fun isDialable(c: Char) = c.isDigit() || c == '+' || c == '*' || c == '#'

    private fun decode(value: String, plusIsSpace: Boolean = false): String = try {
        // URLDecoder treats '+' as a space, which would eat the E.164 prefix of a number.
        URLDecoder.decode(if (plusIsSpace) value else value.replace("+", "%2B"), "UTF-8")
    } catch (e: IllegalArgumentException) {
        value
    }
}
