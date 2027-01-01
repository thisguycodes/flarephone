package codes.thisguy.apps.flarephone

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneApplication::class)
class SignInTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    /** With the button: the sign-in goes on to the passkey by itself. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the sign-in brings the key of the backup without another tap`() {
        val app = RuntimeEnvironment.getApplication() as PhoneApplication
        val workManager = installInertWorkManager(app)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Sign in with Google").performClick()
            compose.waitUntil(10_000) {
                compose.waitForIdle()
                app.container.identity.backupKey != null
            }
            compose.waitUntil(5_000) { workManager.getWorkInfosForUniqueWork("restore").get().isNotEmpty() }
            assertTrue(runBlocking { app.container.restore.run() })
            compose.onNodeWithText("Messages").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Running five minutes late, sorry!"), 5_000)
        }
    }
}
