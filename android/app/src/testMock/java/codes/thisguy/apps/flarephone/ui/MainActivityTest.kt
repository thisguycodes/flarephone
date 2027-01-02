package codes.thisguy.apps.flarephone.ui

import android.Manifest
import android.os.Looper
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.TestApplication
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class)
class MainActivityTest {
    @Test
    fun `opening the app sends and reads what is waiting`() {
        val workManager = installInertWorkManager(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(MainActivity::class.java).create()
        assertEquals(0, workManager.getWorkInfosForUniqueWork("sync").get().size)
        activity.start()
        assertEquals(1, workManager.getWorkInfosForUniqueWork("sync").get().size)
    }

    @Test
    fun `the permissions are asked for together, after the sign-in, once`() {
        val app = RuntimeEnvironment.getApplication() as PhoneApplication
        installInertWorkManager(app)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity.get()).lastRequestedPermission)

        runBlocking { app.container.session.login(GoogleAccount.idToken(app)) }
        // The new state reaches the main thread from another one.
        val end = System.currentTimeMillis() + 5_000
        while (shadowOf(activity.get()).lastRequestedPermission == null && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val asked = shadowOf(activity.get()).lastRequestedPermission
        assertEquals(
            listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.CALL_PHONE),
            asked.requestedPermissions.toList(),
        )

        activity.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity.get()).lastRequestedPermission)
    }

    /** As in a new work profile. The Keystore may hear of the unlocking only after the app is on the screen again. */
    @Test
    fun `a sign-in waits while Android refuses the key, says so, and goes on after unlocking`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as PhoneApplication
        installInertWorkManager(app)
        TestEncryption.keystoreLocked = true
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val login = launch(Dispatchers.Default) { app.container.session.login(GoogleAccount.idToken(app)) }
            withTimeout(5_000) { app.container.vault.keyRefused.first { it } }
            assertFalse(login.isCompleted)

            activity.pause().stop().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            TestEncryption.keystoreLocked = false
            // The pause between two attempts is on the main thread.
            withTimeout(5_000) {
                while (!login.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                    delay(10)
                }
            }
            assertFalse(app.container.vault.keyRefused.value)
        } finally {
            TestEncryption.keystoreLocked = false
        }
    }
}
