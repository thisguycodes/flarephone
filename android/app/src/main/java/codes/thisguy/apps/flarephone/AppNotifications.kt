package codes.thisguy.apps.flarephone

/** A message to announce. [name] is the sender's contact name. */
data class MessageNotice(val from: String, val name: String?, val text: String, val sentAt: Long)

/** Non-call notifications; implemented in the `push` package. */
interface AppNotifications {
    /** The thread on screen: its messages are not announced. */
    var openConversationId: String?

    fun ensureChannels()
    fun showMissedCall(number: String, displayName: String?, callId: String)

    /** Adds [messages], oldest first, to the notification of their conversation. */
    fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean)
    fun cancelMessage(conversationId: String)
}
