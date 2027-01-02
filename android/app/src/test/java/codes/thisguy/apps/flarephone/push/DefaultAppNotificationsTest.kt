package codes.thisguy.apps.flarephone.push

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import androidx.core.app.NotificationCompat.MessagingStyle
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
            conversationId, texts.map { MessageNotice(it, "+12025550123", name, it, sentAt = it.hashCode().toLong()) }, group = false,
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

    /** What Do Not Disturb compares with the contacts: ValidateNotificationPeople reads nothing else. */
    @Test
    fun `Android can look up who a text is from, also on a locked phone`() {
        fun people() = system.activeNotifications.single().notification.run {
            assertEquals(Notification.CATEGORY_MESSAGE, category)
            extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)!!.map { it.uri }
        }
        show("one", "two", name = null)
        assertEquals(listOf("tel:%2B12025550123"), people())
        notifications.cancelMessage("a")
        message("m1", null)
        assertEquals(listOf("tel:%2B12025550123"), people())
        message("m1", "one", announced = true)
        assertEquals(listOf("tel:%2B12025550123"), people())
    }

    private fun message(id: String, text: String?, announced: Boolean = false) =
        notifications.showMessages("a", listOf(MessageNotice(id, "+12025550123", "Ada", text, sentAt = id.hashCode().toLong(), announced)), group = false)

    @Test
    fun `a text that came while the phone was locked is filled in silently, if the notification is still there`() {
        message("m1", "one")
        message("m2", null)
        message("m3", null)
        assertEquals(listOf("one", "New message", "New message"), style("a")!!.messages.map { it.text.toString() })
        message("m2", "two", announced = true)
        assertEquals(listOf("one", "two", "New message"), style("a")!!.messages.map { it.text.toString() })
        assertEquals("silent", system.activeNotifications.single().notification.group)

        notifications.cancelMessage("a")
        message("m3", "three", announced = true)
        assertNull(style("a"))
    }

    @Test
    fun `it goes when its newest message was read on another phone`() {
        message("m1", "one")
        message("m2", null)
        message("m2", "two", announced = true)
        notifications.cancelRead(listOf("m1", "other"))
        assertEquals(2, style("a")!!.messages.size)
        notifications.cancelRead(listOf("m1", "m2"))
        assertNull(style("a"))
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
    fun `the open conversation is not announced`() {
        notifications.openConversationId = "a"
        show("one")
        assertNull(style("a"))
    }
}
