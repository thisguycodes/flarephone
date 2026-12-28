package codes.thisguy.apps.flarephone.push

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PhoneNumbers

/** Missed-call and message notifications. Call notifications live in telecom/CallNotifications. */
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
    }

    override fun showMissedCall(number: String, displayName: String?, callId: String) {
        val caller = displayName?.takeIf { it.isNotBlank() } ?: number.ifBlank { context.getString(R.string.unknown_caller) }
        val notification = NotificationCompat.Builder(context, CHANNEL_MISSED_CALLS)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle("Missed call")
            .setContentText(caller)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setAutoCancel(true)
            .setContentIntent(activity(callId.hashCode(), AppIntents.openRecents(context)))
            .build()
        post(callId, ID_MISSED_CALL, notification)
    }

    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) {
        if (conversationId == openConversationId) return
        // The posted notification holds the messages shown so far.
        val style = manager.activeNotifications.firstOrNull { it.tag == conversationId && it.id == ID_MESSAGE }
            ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            ?: NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
        for (message in messages) {
            val name = message.name ?: PhoneNumbers.format(message.from)
            style.addMessage(message.text, message.sentAt, Person.Builder().setKey(message.from).setName(name).build())
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setStyle(style.setGroupConversation(group))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(
                activity(conversationId.hashCode(), AppIntents.openConversation(context, conversationId)),
            )
            .build()
        post(conversationId, ID_MESSAGE, notification)
    }

    override fun cancelMessage(conversationId: String) {
        manager.cancel(conversationId, ID_MESSAGE)
    }

    override fun cancelAll() {
        openConversationId = null
        // Android leaves a foreground-service notification, such as a call, alone.
        manager.cancelAll()
    }

    private fun activity(requestCode: Int, intent: android.content.Intent): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @SuppressLint("MissingPermission") // Checked by canPost().
    private fun post(tag: String, id: Int, notification: android.app.Notification) {
        if (!canPost()) return
        try {
            manager.notify(tag, id, notification)
        } catch (e: SecurityException) {
            // Permission revoked between the check and the post.
        }
    }

    private fun canPost(): Boolean {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return granted && manager.areNotificationsEnabled()
    }

    companion object {
        const val CHANNEL_MISSED_CALLS = "missed_calls"
        const val CHANNEL_MESSAGES = "messages"
        // One notification per call / conversation: the tag carries the id.
        private const val ID_MISSED_CALL = 2001
        private const val ID_MESSAGE = 2002
    }
}
