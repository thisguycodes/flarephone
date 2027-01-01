package codes.thisguy.apps.flarephone

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.FakeBackendApi
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.Attachment.Place
import codes.thisguy.apps.flarephone.data.Backup
import codes.thisguy.apps.flarephone.data.PasskeyFile
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.messageFile
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.ui.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity

/** The whole app against the mock backend, with real encryption. */
@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneApplication::class)
class SignedInAppTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val container = app.container

    @Before
    fun signIn() = runBlocking {
        installInertWorkManager(app)
        container.session.login(GoogleAccount.idToken(app)) {}
        // A text can come before the history.
        assertTrue(container.sync.run())
        container.backupPasskey.protect(app)
        assertTrue(container.restore.run())
        assertTrue(container.sync.run())
    }

    @Test
    fun `the history comes from the backup, a text is delivered and its reply comes by push`() = runBlocking {
        val conversations = container.messages.conversations.first()
        assertEquals(3, conversations.size)
        assertEquals(0, conversations.sumOf { it.unreadCount })
        assertEquals(5, container.calls.observeAll().first().size)
        assertEquals("line-1", (container.session.state.value as SessionState.LoggedIn).line?.id)
        val messages = conversations.flatMap { container.messages.messages(it.id).first() }
        val photo = messages.single { it.attachments.isNotEmpty() }
        assertEquals(Place.HERE, photo.attachments.single().place)
        assertTrue(app.messageFile(photo.id, 0).length() > 0)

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

        // Nothing is left at the backend once it is in the backup.
        assertEquals(Backup.Result.COMPLETE, container.backup.run())
        assertTrue(container.backend.readQueue(QueueRequest(0, container.identity.publicKey)).entries.size <= 1)
    }

    @Test
    fun `a call rings, one meanwhile is missed, and both are in the history`() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val backend = container.backend as FakeBackendApi
        val calls = container.callManager
        suspend fun await(what: suspend () -> Boolean) = withTimeout(5_000) {
            while (!what()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        val first = backend.simulateIncomingCall("+12025550123")
        await { calls.active?.state?.value?.phase == CallPhase.RINGING }
        await { container.calls.byId(first) != null }

        val second = backend.simulateIncomingCall("+12025550142")
        assertTrue(container.sync.run())
        assertEquals(first, calls.active!!.state.value.callId)
        val manager = app.getSystemService(NotificationManager::class.java)
        await { manager.activeNotifications.any { it.tag == second } }

        calls.active!!.hangup()
        await { container.calls.hasEnded(first) }
        assertEquals(CallEndReason.DECLINED, container.calls.byId(first)?.endReason)
        assertEquals("+12025550142" to true, container.calls.byId(second)!!.let { it.remoteNumber to it.missed })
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
    fun `without the key the bar asks for the passkey, and a tap brings it back`() {
        val key = container.identity.backupKey
        container.identity.backupKey = null
        ActivityScenario.launch(MainActivity::class.java).use {
            val bar = hasText("Your earlier messages are locked. Unlock them with your passkey.")
            compose.waitUntilAtLeastOneExists(bar, 5_000)
            compose.onNode(bar).performClick()
            compose.waitUntilDoesNotExist(bar, 5_000)
            compose.waitUntil(5_000) { container.identity.backupKey.contentEquals(key) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a passkey that fails does not bring the questions for permissions back`() {
        val key = container.identity.backupKey
        container.identity.backupKey = null
        val (file, content) = runBlocking {
            container.drive.list().single { PasskeyFile.isFile(it.name) }.let { it to container.drive.read(it.id) }
        }
        fun write(bytes: ByteArray) = runBlocking { container.drive.write(file.id, file.name, mac = "", bytes) }
        write(ByteArray(60) { 1 })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun asked(): ShadowActivity.PermissionsRequest? {
                var request: ShadowActivity.PermissionsRequest? = null
                scenario.onActivity { request = shadowOf(it).lastRequestedPermission }
                return request
            }
            compose.waitUntil(5_000) { asked() != null }
            val first = asked()!!
            scenario.onActivity {
                it.onRequestPermissionsResult(
                    first.requestCode, first.requestedPermissions, IntArray(first.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
                )
            }
            val bar = hasText("Your earlier messages are locked. Unlock them with your passkey.")
            compose.waitUntilAtLeastOneExists(bar, 5_000)
            compose.onNode(bar).performClick()
            compose.waitUntilAtLeastOneExists(hasText("This passkey does not open your backup."), 5_000)
            compose.waitForIdle()
            assertSame(first, asked())

            write(content)
            compose.onNodeWithText("Try again").performClick()
            compose.waitUntil(5_000) { container.identity.backupKey.contentEquals(key) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `an overdue backup shows, and a tap starts it without the charger`() = runBlocking {
        val workManager = installInertWorkManager(app)
        AppDatabase.create(app).run {
            stateDao().setLastBackup(0)
            close()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            val bar = hasText("Messages have not been backed up since", substring = true)
            compose.waitUntilAtLeastOneExists(bar, 5_000)
            compose.onNode(bar).performClick()
            assertEquals(1, workManager.getWorkInfosForUniqueWork("restore").get().size)
            assertTrue(container.restore.run())
            compose.waitUntilDoesNotExist(bar, 5_000)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `signing out asks first and can be cancelled`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Sign out").performScrollTo().performClick()
            compose.onNodeWithText("This demo has no real backup", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("This demo has no real backup", substring = true).assertDoesNotExist()
        }
    }
}
