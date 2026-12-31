package codes.thisguy.apps.flarephone.ui

import android.Manifest
import android.os.Looper
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneApplication::class)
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

        runBlocking { app.container.session.login(GoogleAccount.idToken(app)!!) {} }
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
}
