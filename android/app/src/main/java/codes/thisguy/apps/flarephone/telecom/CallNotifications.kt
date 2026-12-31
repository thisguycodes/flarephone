package codes.thisguy.apps.flarephone.telecom

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PhoneNumbers

/**
 * The single CallStyle notification of the call. It is always posted under [NOTIFICATION_ID] and
 * updated in place from incoming to ongoing: Telecom ties the app's foreground priority to it.
 *
 * The system rings: the incoming channel has the ringtone and the vibration, so ringer mode and Do
 * Not Disturb apply. The ongoing channel is silent, and moving the notification there stops the ring.
 */
internal class CallNotifications(private val context: Context) {

    fun ensureChannels() {
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_INCOMING, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName("Incoming calls")
                .setSound(
                    Settings.System.DEFAULT_RINGTONE_URI,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setVibrationEnabled(true)
                .setVibrationPattern(VIBRATION_PATTERN)
                .build(),
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ONGOING, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Ongoing calls")
                .build(),
        )
    }

    /** [call] is null only for the brief window where the service runs without a call. */
    fun build(call: CallUiState?): Notification {
        val ringing = call?.takeIf { it.phase == CallPhase.RINGING }
        val person = Person.Builder()
            .setName(
                call?.displayName?.takeIf { it.isNotBlank() }
                    ?: call?.remoteNumber?.let { PhoneNumbers.format(it) }?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.unknown_caller),
            )
            .setImportant(true)
            // Do Not Disturb looks the caller up by this, for its contact exceptions.
            .setUri(call?.remoteNumber?.takeIf { it.isNotBlank() }?.let { Uri.fromParts("tel", it, null).toString() })
            .build()
        val callScreen = PendingIntent.getActivity(
            context, REQUEST_SCREEN, AppIntents.callScreen(context), PENDING_FLAGS,
        )
        val builder = NotificationCompat.Builder(context, if (ringing != null) CHANNEL_INCOMING else CHANNEL_ONGOING)
            .setSmallIcon(if (ringing != null) android.R.drawable.sym_call_incoming else android.R.drawable.sym_action_call)
            .setContentIntent(callScreen)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addPerson(person)
        if (ringing != null) {
            builder
                .setFullScreenIntent(callScreen, true)
                .setStyle(
                    NotificationCompat.CallStyle.forIncomingCall(
                        person,
                        action(CallActionReceiver.ACTION_DECLINE, REQUEST_DECLINE),
                        PendingIntent.getActivity(
                            context, REQUEST_ANSWER, AppIntents.answerCall(context, ringing.callId), PENDING_FLAGS,
                        ),
                    ),
                )
        } else {
            builder
                .setContentText(statusText(call))
                .setStyle(
                    NotificationCompat.CallStyle.forOngoingCall(
                        person, action(CallActionReceiver.ACTION_HANGUP, REQUEST_HANGUP),
                    ),
                )
            val connectedAt = call?.connectedAt
            if (connectedAt != null) builder.setWhen(connectedAt).setUsesChronometer(true).setShowWhen(true)
        }
        return builder.build().apply {
            // Rings until the notification changes. CallService posts it once per call, because a
            // repeated post can stop the ring.
            if (ringing != null) flags = flags or Notification.FLAG_INSISTENT
        }
    }

    private fun statusText(call: CallUiState?): String = when (call?.phase) {
        CallPhase.DIALING -> "Calling…"
        CallPhase.CONNECTING -> "Connecting…"
        CallPhase.ACTIVE -> when {
            call.held -> "On hold"
            call.muted -> "Ongoing call · muted"
            else -> "Ongoing call"
        }
        else -> "Call"
    }

    private fun action(action: String, requestCode: Int): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode,
        Intent(action).setClass(context, CallActionReceiver::class.java),
        PENDING_FLAGS,
    )

    companion object {
        /** Stable for the whole call; never cancel-and-repost under another id. */
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_INCOMING = "calls_ringing"
        const val CHANNEL_ONGOING = "calls_ongoing"

        private val VIBRATION_PATTERN = longArrayOf(0, 1_000, 1_000)

        private const val PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private const val REQUEST_SCREEN = 1
        private const val REQUEST_ANSWER = 2
        private const val REQUEST_DECLINE = 3
        private const val REQUEST_HANGUP = 4
    }
}
