package codes.thisguy.apps.flarephone.telecom

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.media.AudioAttributes
import android.provider.Settings
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.backend.CallDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CallNotificationsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val notifications = CallNotifications(app).also { it.ensureChannels() }

    private fun build(phase: CallPhase, callId: String = "c1", number: String = "+12025550101") =
        notifications.build(CallUiState(callId, CallDirection.INBOUND, "line", number, "Ada", phase))

    private fun channelOf(notification: Notification) =
        app.getSystemService(NotificationManager::class.java).getNotificationChannel(notification.channelId)

    private fun answerIntent(notification: Notification): PendingIntent =
        notification.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!

    private fun flag(notification: Notification, flag: Int) = notification.flags and flag != 0

    @Test
    fun `the system rings and vibrates until the notification changes`() {
        val ringing = build(CallPhase.RINGING)
        assertTrue(flag(ringing, Notification.FLAG_INSISTENT))
        val channel = channelOf(ringing)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(Settings.System.DEFAULT_RINGTONE_URI, channel.sound)
        assertEquals(AudioAttributes.USAGE_NOTIFICATION_RINGTONE, channel.audioAttributes.usage)
        assertTrue(channel.shouldVibrate())
    }

    @Test
    fun `every later phase is silent`() {
        for (phase in CallPhase.entries - CallPhase.RINGING) {
            val notification = build(phase)
            assertTrue("$phase", !flag(notification, Notification.FLAG_INSISTENT))
            assertEquals("$phase", NotificationManager.IMPORTANCE_LOW, channelOf(notification).importance)
            assertNull("$phase", notification.fullScreenIntent)
        }
    }

    @Test
    fun `the caller is named by number, so that Do Not Disturb can match contacts`() {
        // ValidateNotificationPeople reads this list, and not the person of the style.
        fun callerUri(number: String) = build(CallPhase.RINGING, number = number).run {
            assertEquals(Notification.CATEGORY_CALL, category)
            extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)!!.single().uri
        }
        assertEquals("tel:%2B12025550101", callerUri("+12025550101"))
        assertNull(callerUri(""))
    }

    @Test
    fun `answer opens the call screen for exactly the ringing call`() {
        val answer = answerIntent(build(CallPhase.RINGING, "c1"))
        assertTrue(answer.isActivity)
        val intent = shadowOf(answer).savedIntent
        assertEquals(AppIntents.CALL_ACTIVITY, intent.component?.className)
        assertEquals("c1", intent.getStringExtra(AppIntents.EXTRA_ANSWER_CALL_ID))

        // The next call must not turn the first call's button into an answer for itself.
        assertNotEquals(answer, answerIntent(build(CallPhase.RINGING, "c2")))
        assertEquals("c1", shadowOf(answer).savedIntent.getStringExtra(AppIntents.EXTRA_ANSWER_CALL_ID))
    }

    @Test
    fun `opening the call screen does not answer`() {
        val ringing = build(CallPhase.RINGING)
        for (open in listOf(ringing.contentIntent, ringing.fullScreenIntent)) {
            assertNull(shadowOf(open).savedIntent.getStringExtra(AppIntents.EXTRA_ANSWER_CALL_ID))
        }
    }
}
