package codes.thisguy.apps.flarephone.push

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.core.app.NotificationCompat.MessagingStyle
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.data.CallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DefaultAppNotificationsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val system = context.getSystemService(NotificationManager::class.java)
    private val notifications = DefaultAppNotifications(context)

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.ensureChannels()
    }

    private fun show(vararg texts: String, conversationId: String = "a", name: String? = "Ada") =
        notifications.showMessages(
            conversationId, texts.map { MessageNotice("+12025550123", name, it, sentAt = 1) }, group = false,
        )

    private fun style(conversationId: String): MessagingStyle? =
        system.activeNotifications.singleOrNull { it.tag == conversationId }
            ?.let { MessagingStyle.extractMessagingStyleFromNotification(it.notification) }

    @Test
    fun `messages of a conversation add up in one notification`() {
        show("one", "two")
        show("three", name = null)
        show("other", conversationId = "b")

        val messages = style("a")!!.messages
        assertEquals(listOf("one", "two", "three"), messages.map { it.text.toString() })
        assertEquals(listOf("Ada", "Ada", "+1 202-555-0123"), messages.map { it.person?.name.toString() })
        assertEquals(1, style("b")!!.messages.size)

        notifications.cancelMessage("a")
        show("four")
        assertEquals(listOf("four"), style("a")!!.messages.map { it.text.toString() })
    }

    @Test
    fun `a missed call has one notification, with the time of the call`() {
        val call = CallRecord(
            "c1", null, "line1", CallDirection.INBOUND, "+12025550123", startedAt = 5, answeredAt = null, endedAt = 9,
            endReason = CallEndReason.TIMEOUT,
        )
        notifications.showMissedCall(call, "Ada")
        notifications.showMissedCall(call, null)
        val posted = system.activeNotifications.single().notification
        assertEquals("+1 202-555-0123", posted.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(5, posted.`when`)
        assertEquals(Notification.FLAG_ONLY_ALERT_ONCE, posted.flags and Notification.FLAG_ONLY_ALERT_ONCE)
    }

    @Test
    fun `each kind of notice is there once`() {
        notifications.showNotice(Notice.GAP)
        notifications.showNotice(Notice.GAP)
        // 2001-09-09, 01:46:40 UTC.
        notifications.showNotice(Notice.UNREADABLE_ENTRY, time = 1_000_000_000_000)
        val titles = system.activeNotifications.map { it.notification.extras.getString(Notification.EXTRA_TITLE)!! }
        assertEquals(2, titles.size)
        assertEquals("Some calls and texts may be missing.", titles.single { "Some calls" in it })
        val unreadable = titles.single { "Something from" in it }
        assertTrue(unreadable, Regex("Something from Sep [89], 2001.*:46.* could not be read\\.").matches(unreadable))

        notifications.cancelNotice(Notice.GAP)
        assertEquals(Notice.UNREADABLE_ENTRY.name, system.activeNotifications.single().tag)
    }

    @Test
    fun `an earlier backup without its key leads to the code for another phone, other notices to the app`() {
        fun opened(notice: Notice): String? {
            notifications.showNotice(notice)
            val posted = system.activeNotifications.single { it.tag == notice.name }.notification
            return shadowOf(posted.contentIntent).savedIntent.action
        }
        assertEquals(AppIntents.ACTION_GET_KEY, opened(Notice.OTHER_BACKUP))
        assertEquals(Intent.ACTION_MAIN, opened(Notice.GAP))
    }

    @Test
    fun `the open conversation is not announced`() {
        notifications.openConversationId = "a"
        show("one")
        assertNull(style("a"))
    }
}
