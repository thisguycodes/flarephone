package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
}
