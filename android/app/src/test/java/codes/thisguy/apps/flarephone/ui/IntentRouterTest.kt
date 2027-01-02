package codes.thisguy.apps.flarephone.ui

import android.content.Intent
import android.net.Uri
import codes.thisguy.apps.flarephone.AppIntents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class IntentRouterTest {
    private fun parse(action: String?, data: String? = null, conversationId: String? = null, body: String? = null) =
        IntentRouter.parse(action, data, conversationId, body)

    @Test
    fun `launcher intent has no destination`() {
        assertNull(parse("android.intent.action.MAIN"))
        assertNull(parse(null))
    }

    @Test
    fun `bare dial opens an empty dial pad`() {
        assertEquals(IntentDestination.Dial(""), parse(DIAL))
    }

    @Test
    fun `dial tel keeps the plus and strips formatting`() {
        assertEquals(IntentDestination.Dial("+14155550123"), parse(DIAL, "tel:+1-415-555-0123"))
        assertEquals(IntentDestination.Dial("+14155550123"), parse(DIAL, "tel:%2B1%20(415)%20555%200123"))
    }

    @Test
    fun `view tel drops rfc3966 parameters`() {
        assertEquals(IntentDestination.Dial("4155550123"), parse(VIEW, "tel:4155550123;ext=22"))
    }

    @Test
    fun `tel drops post-dial digits`() {
        assertEquals(IntentDestination.Dial("+18005551212"), parse(VIEW, "tel:+18005551212,,1234#"))
        assertEquals(IntentDestination.Dial("+18005551212"), parse(VIEW, "tel:+18005551212%2C%2C1234%23"))
        assertEquals(IntentDestination.Dial("+18005551212"), parse(VIEW, "tel:+18005551212%3B1234"))
    }

    @Test
    fun `tel scheme is case insensitive and keeps star and pound`() {
        assertEquals(IntentDestination.Dial("*67#"), parse(DIAL, "TEL:*67%23"))
    }

    @Test
    fun `sendto sms with one recipient`() {
        assertEquals(IntentDestination.Compose(listOf("+14155550123"), null), parse(SENDTO, "sms:+14155550123"))
        assertEquals(IntentDestination.Compose(listOf("4155550123"), null), parse(SENDTO, "smsto:(415) 555-0123"))
    }

    @Test
    fun `sms with several recipients and a body`() {
        assertEquals(
            IntentDestination.Compose(listOf("+14155550123", "+14155550124"), "hi+there & more"),
            parse(VIEW, "sms:+14155550123,+14155550124;+14155550123?body=hi+there%20%26%20more"),
        )
    }

    @Test
    fun `sms body extra is used when the uri has none`() {
        assertEquals(
            IntentDestination.Compose(listOf("5551234"), "from extra"),
            parse(SENDTO, "smsto:5551234", body = "from extra"),
        )
    }

    @Test
    fun `sms without recipient opens the recipient picker`() {
        assertEquals(IntentDestination.Compose(emptyList(), "hello"), parse(SENDTO, "sms:?body=hello"))
    }

    @Test
    fun `app deep links`() {
        assertEquals(
            IntentDestination.Conversation("c1"),
            parse(AppIntents.ACTION_OPEN_CONVERSATION, conversationId = "c1"),
        )
        assertNull(parse(AppIntents.ACTION_OPEN_CONVERSATION))
        assertEquals(IntentDestination.Recents, parse(AppIntents.ACTION_OPEN_RECENTS))
    }

    @Test
    fun `call back from the system call log`() {
        assertEquals(IntentDestination.CallBack("t1"), IntentRouter.parse(CALL_BACK, null, null, null, telecomId = "t1"))
        assertEquals(IntentDestination.Dial(""), parse(CALL_BACK))
    }

    @Test
    fun `only under the name that other apps cannot use does a number get called, and once`() {
        val app = RuntimeEnvironment.getApplication()
        val call = AppIntents.placeCall(app, "+14155550123")
        assertEquals(IntentDestination.Call("+14155550123"), IntentRouter.parse(call))
        assertNull(IntentRouter.parse(Intent(call).setClassName(app, AppIntents.MAIN_ACTIVITY)))
        assertNull(IntentRouter.parse(Intent(call).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
    }

    @Test
    fun `the link of a pairing code is kept whole, but not in a log`() {
        for (link in listOf("https://flarephone.app/pair#0123", "https://flarephone.app/pair")) {
            assertEquals(IntentDestination.SendHistory(link), parse(VIEW, link))
        }
        assertEquals("SendHistory", IntentDestination.SendHistory("https://flarephone.app/pair#0123").toString())
        val scanned = Intent(VIEW, Uri.parse("https://flarephone.app/pair#0123"))
        assertEquals(IntentDestination.SendHistory("https://flarephone.app/pair#0123"), IntentRouter.parse(scanned))
        // Opened again from the recent apps.
        assertNull(IntentRouter.parse(Intent(scanned).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertNull(parse(SENDTO, "https://flarephone.app/pair#0123"))
        assertNull(parse(VIEW, "https://flarephone.app/other#0123"))
        assertNull(parse(VIEW, "https://example.com/pair#0123"))
    }

    @Test
    fun `unrelated schemes are ignored`() {
        assertNull(parse(VIEW, "https://example.com"))
        assertNull(parse(SENDTO, "mailto:a@example.com"))
        assertNull(parse(SENDTO, "tel:123"))
    }

    private companion object {
        const val DIAL = "android.intent.action.DIAL"
        const val VIEW = "android.intent.action.VIEW"
        const val CALL_BACK = "android.telecom.action.CALL_BACK"
        const val SENDTO = "android.intent.action.SENDTO"
    }
}
