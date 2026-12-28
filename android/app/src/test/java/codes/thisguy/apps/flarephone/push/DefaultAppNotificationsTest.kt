package codes.thisguy.apps.flarephone.push

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat.MessagingStyle
import codes.thisguy.apps.flarephone.MessageNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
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
    fun `the open conversation is not announced`() {
        notifications.openConversationId = "a"
        show("one")
        assertNull(style("a"))
    }

    @Test
    fun `sign-out removes everything`() {
        notifications.openConversationId = "b"
        show("one")
        notifications.showMissedCall("+12025550123", null, "c1")
        assertEquals(2, system.activeNotifications.size)

        notifications.cancelAll()

        assertTrue(system.activeNotifications.isEmpty())
        assertNull(notifications.openConversationId)
    }
}
