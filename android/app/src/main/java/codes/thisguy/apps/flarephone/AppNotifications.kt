package codes.thisguy.apps.flarephone

import androidx.annotation.StringRes
import codes.thisguy.apps.flarephone.data.CallRecord

/**
 * A message to announce. [name] is the sender's contact name. Without a [text], because the phone is locked, the notification
 * only says that there is one. If that was [announced] already, now the text takes its place.
 */
data class MessageNotice(
    val id: String, val from: String, val name: String?, val text: String?, val sentAt: Long, val announced: Boolean = false,
)

/** Something the user should know. A [title] may name the time. */
enum class Notice(@StringRes val title: Int, @StringRes val text: Int) {
    SIGN_IN_AGAIN(R.string.notice_sign_in, R.string.notice_sign_in_text),
    UNREADABLE_ENTRY(R.string.notice_unreadable_entry, R.string.notice_unreadable_entry_text),
    GAP(R.string.notice_gap, R.string.notice_gap_text),
}

/** Non-call notifications; implemented in the `push` package. */
interface AppNotifications {
    /** The thread on screen: its messages are not announced. */
    var openConversationId: String?

    fun ensureChannels()

    /** Alerts once per call, also if it is called again while the notification is there. */
    fun showMissedCall(call: CallRecord, name: String?)

    /** Adds [messages], oldest first, to the notification of their conversation. */
    fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean)
    fun cancelMessage(conversationId: String)

    /** Messages were read on another phone, which always reads a whole conversation: removes those whose newest message is in [ids]. */
    fun cancelRead(ids: List<String>)

    /** Replaces an earlier one of the same kind. [time] is when it happened. */
    fun showNotice(notice: Notice, time: Long = System.currentTimeMillis())
    fun cancelNotice(notice: Notice)
}
