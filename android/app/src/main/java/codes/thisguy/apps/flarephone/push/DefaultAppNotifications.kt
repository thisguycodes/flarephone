package codes.thisguy.apps.flarephone.push

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.PhoneNumbers

/** Missed calls, messages and notices. Call notifications live in telecom/CallNotifications. */
class DefaultAppNotifications(context: Context) : AppNotifications {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)

    @Volatile
    override var openConversationId: String? = null

    override fun ensureChannels() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_MISSED_CALLS, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("Missed calls")
                .build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_MESSAGES, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName("Messages")
                .build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_NOTICES, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("Problems")
                .build(),
        )
    }

    override fun showMissedCall(call: CallRecord, name: String?) {
        val caller = name ?: PhoneNumbers.format(call.remoteNumber).ifBlank { context.getString(R.string.unknown_caller) }
        val notification = NotificationCompat.Builder(context, CHANNEL_MISSED_CALLS)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle("Missed call")
            .setContentText(caller)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            // It may be learned from the queue long after the call.
            .setWhen(call.startedAt)
            .setShowWhen(true)
            .setContentIntent(activity(call.callId.hashCode(), AppIntents.openRecents(context)))
            .build()
        post(call.callId, ID_MISSED_CALL, notification)
    }

    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) {
        if (conversationId == openConversationId) return
        // The posted notification holds the messages shown so far.
        val shown = posted().firstOrNull { it.tag == conversationId }?.notification
        val (announced, new) = messages.partition { it.announced }
        // The user has removed it.
        if (shown == null && new.isEmpty()) return
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
        val earlier = shown?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }?.messages.orEmpty()
        for (message in earlier) {
            val text = announced.firstOrNull { it.from == message.person?.key && it.sentAt == message.timestamp }?.text ?: message.text
            style.addMessage(text, message.timestamp, message.person)
        }
        for (message in new) {
            val name = message.name ?: PhoneNumbers.format(message.from)
            // Do Not Disturb looks the sender up by the address, for its contact exceptions.
            val sender = Person.Builder().setKey(message.from).setName(name).setUri(Uri.fromParts("tel", message.from, null).toString()).build()
            style.addMessage(message.text ?: context.getString(R.string.notification_new_message), message.sentAt, sender)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setStyle(style.setGroupConversation(group))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setSilent(new.isEmpty())
            .addExtras(Bundle().apply { putString(NEWEST, new.lastOrNull()?.id ?: shown?.extras?.getString(NEWEST)) })
            .setContentIntent(
                activity(conversationId.hashCode(), AppIntents.openConversation(context, conversationId)),
            )
            // Android does not take them from the style.
            .apply { style.messages.mapNotNull { it.person }.distinctBy { it.key }.forEach(::addPerson) }
            .build()
        post(conversationId, ID_MESSAGE, notification)
    }

    override fun cancelMessage(conversationId: String) {
        manager.cancel(conversationId, ID_MESSAGE)
    }

    override fun cancelRead(ids: List<String>) =
        posted().filter { it.notification.extras.getString(NEWEST) in ids }.forEach { manager.cancel(it.tag, ID_MESSAGE) }

    private fun posted() = manager.activeNotifications.filter { it.id == ID_MESSAGE }

    override fun showNotice(notice: Notice, time: Long) {
        val text = context.getString(notice.text)
        val notification = NotificationCompat.Builder(context, CHANNEL_NOTICES)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(notice.title, DateUtils.formatDateTime(context, time, WITH_DATE)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(activity(notice.ordinal, AppIntents.openApp(context)))
            .build()
        post(notice.name, ID_NOTICE, notification)
    }

    override fun cancelNotice(notice: Notice) = manager.cancel(notice.name, ID_NOTICE)

    private fun activity(requestCode: Int, intent: android.content.Intent): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @SuppressLint("MissingPermission") // Without it Android drops the notification.
    private fun post(tag: String, id: Int, notification: android.app.Notification) = manager.notify(tag, id, notification)

    companion object {
        const val CHANNEL_MISSED_CALLS = "missed_calls"
        const val CHANNEL_MESSAGES = "messages"
        const val CHANNEL_NOTICES = "notices"
        private const val WITH_DATE = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
        /** Extra: the id of the newest message in the notification. */
        private const val NEWEST = "codes.thisguy.apps.flarephone.newest"
        // One notification per call, conversation or notice: the tag says which.
        private const val ID_MISSED_CALL = 2001
        private const val ID_MESSAGE = 2002
        private const val ID_NOTICE = 2003
    }
}
