package codes.thisguy.apps.flarephone

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import android.telecom.TelecomManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.FakeBackendApi
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.Waiting
import codes.thisguy.apps.flarephone.data.decrypt
import codes.thisguy.apps.flarephone.data.mediaFile
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.ui.MainActivity
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The whole app against the mock backend, with real encryption. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class)
class SignedInAppTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val container = app.container

    @Before
    fun signIn() = runBlocking {
        installInertWorkManager(app)
        container.session.login(GoogleAccount.idToken(app))
        assertTrue(container.sync.run())
    }

    @Test
    fun `the history is there, a text is delivered and its reply comes by push`() = runBlocking {
        val conversations = container.messages.conversations.first()
        assertEquals(3, conversations.size)
        assertEquals(0, conversations.sumOf { it.unreadCount })
        assertEquals(5, container.vault.db().callDao().all().size)
        assertEquals("line-1", (container.session.state.value as SessionState.LoggedIn).line?.id)
        val messages = conversations.flatMap { container.messages.messages(it.id).first() }
        val photo = messages.single { it.attachments.isNotEmpty() }
        val picture = app.mediaFile(photo.id, 0).decrypt(photo.attachments.single().key!!).use { it.readBytes() }
        assertEquals("PNG", picture.copyOfRange(1, 4).decodeToString())

        val thread = "line-1:+12025550142"
        container.messages.send(thread, "hello", emptyList())
        assertTrue(container.sync.run())
        val sent = container.messages.messages(thread).first().last()
        assertEquals("hello" to MessageStatus.SENT, sent.text to sent.status)
        // No sync from here on.
        val after = withTimeout(20_000) { container.messages.messages(thread).first { it.last().text == "You said: \"hello\"" } }
        assertEquals(MessageStatus.DELIVERED, after.single { it.id == sent.id }.status)
        // Of the reply, which is announced after it is stored, and of nothing older. No notices either.
        val manager = app.getSystemService(NotificationManager::class.java)
        withTimeout(5_000) { while (manager.activeNotifications.isEmpty()) delay(10) }
        assertEquals(listOf(thread), manager.activeNotifications.map { it.tag })

        // Nothing is left at the backend once it is stored here.
        assertTrue(container.sync.run())
        assertTrue(container.backend.readQueue(QueueRequest(0, container.identity.publicKey, container.identity.contentKey)).entries.size <= 1)
    }

    @Test
    fun `a call rings, one meanwhile is missed, and both are in the history`() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val backend = container.backend as FakeBackendApi
        val calls = container.callManager
        val history = container.vault.db().callDao()
        suspend fun await(what: suspend () -> Boolean) = withTimeout(5_000) {
            while (!what()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        val first = backend.simulateIncomingCall("+12025550123")
        await { calls.active?.state?.value?.phase == CallPhase.RINGING }
        await { history.byId(first) != null }

        val second = backend.simulateIncomingCall("+12025550142")
        assertTrue(container.sync.run())
        assertEquals(first, calls.active!!.state.value.callId)
        val manager = app.getSystemService(NotificationManager::class.java)
        await { manager.activeNotifications.any { it.tag == second } }

        calls.active!!.hangup()
        await { history.byId(first)?.endReason != null }
        assertEquals(CallEndReason.DECLINED, history.byId(first)?.endReason)
        assertEquals("+12025550142" to true, history.byId(second)!!.let { it.remoteNumber to it.missed })
        assertTrue(manager.activeNotifications.none { it.tag == first })
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a refused token leaves the messages and asks for the sign-in`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Sign in with Google").assertDoesNotExist()
            container.identity.replace(container.identity.token.value!!, null)
            compose.waitUntilAtLeastOneExists(hasText("Sign in again to call and to receive texts."), 5_000)
            compose.onNodeWithText("Messages").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Running five minutes late, sorry!"), 5_000)

            compose.onNodeWithText("Sign in again to call and to receive texts.").performClick()
            compose.onNodeWithContentDescription("Sign in with Google").assertIsDisplayed().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Keypad"), 5_000)
            compose.onNodeWithText("Sign in again to call and to receive texts.").assertDoesNotExist()
            assertEquals(false, (container.session.state.value as SessionState.LoggedIn).signInAgain)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `calling back from Android's call log finds a call that came while the phone was locked`() {
        val rows = List(200) {
            val id = UUID.randomUUID().toString()
            listOf(
                QueueItem.CallStarted(id, "line-1", CallDirection.INBOUND, "+12025550123", startedAt = 100),
                QueueItem.CallEnded(id, CallEndReason.REMOTE_HANGUP, answeredAt = 110, endedAt = 120, telecomId = "telecom-$it"),
            )
        }.flatten().map { Waiting(it, number = null, System.currentTimeMillis(), announced = true) }
        runBlocking { container.phone.waitingDao().insert(rows) }
        val intent = Intent(app, MainActivity::class.java).setAction(TelecomManager.ACTION_CALL_BACK)
            .putExtra(TelecomManager.EXTRA_UUID, "telecom-199")
        ActivityScenario.launch<MainActivity>(intent).use {
            compose.waitUntilAtLeastOneExists(hasText("202-555-0123", substring = true), 10_000)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `signing out asks first and can be cancelled`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Sign out").performScrollTo().performClick()
            compose.onNodeWithText("This deletes your messages", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("This deletes your messages", substring = true).assertDoesNotExist()
        }
    }
}
