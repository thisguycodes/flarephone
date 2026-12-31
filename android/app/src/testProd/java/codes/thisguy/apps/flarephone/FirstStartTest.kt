package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.AppState
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.ui.MainActivity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
class FirstStartTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app: Application = RuntimeEnvironment.getApplication()

    @Test
    @Config(application = PhoneApplication::class)
    fun `the app opens with the sign-in`() {
        installInertWorkManager(app)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Sign in with Google").assertIsDisplayed()
        }
    }

    @Test
    fun `nothing of the mock is left when the real app is installed over it`() = runBlocking {
        val identity = File(app.noBackupFilesDir, "identity.json")
        Identity(identity).run {
            claim("1")
            signedIn("mock.1.token")
        }
        AppDatabase.create(app).run {
            stateDao().save(AppState("1", "thisguy@example.com", "ThisGuy", restored = true, lastBackup = 0))
            close()
        }
        File(app.filesDir, "mock-server.json").writeText("{}")

        ReflectionHelpers.callInstanceMethod<Unit>(
            PhoneApplication(), "attachBaseContext", ClassParameter.from(Context::class.java, app.baseContext),
        )
        assertFalse(identity.exists())
        assertFalse(File(app.filesDir, "mock-server.json").exists())
        AppDatabase.create(app).run {
            assertNull(stateDao().get())
            close()
        }
    }
}
