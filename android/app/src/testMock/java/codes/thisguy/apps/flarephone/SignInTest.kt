package codes.thisguy.apps.flarephone

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.FakeBackendApi
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.ui.MainActivity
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

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the history of the demo is there after the sign-in without another tap`() {
        installInertWorkManager(RuntimeEnvironment.getApplication())
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Sign in with Google").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Messages"), 10_000)
            compose.onNodeWithText("Messages").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Running five minutes late, sorry!"), 5_000)
        }
    }

    /** The mock knows no other phone by itself. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `with another phone the code comes by itself, once, and can wait`() {
        val app = RuntimeEnvironment.getApplication() as PhoneApplication
        installInertWorkManager(app)
        (app.container.backend as FakeBackendApi).otherDevices = true
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Sign in with Google").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Not now"), 10_000)
            compose.onNodeWithText("Get messages from another phone").assertExists()
            compose.onNodeWithText("Not now").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Keypad"), 5_000)
            it.recreate()
            compose.waitUntilAtLeastOneExists(hasText("Keypad"), 5_000)
            compose.onNodeWithText("Not now").assertDoesNotExist()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the link of another phone waits for the sign-in`() {
        val app = RuntimeEnvironment.getApplication() as PhoneApplication
        installInertWorkManager(app)
        val newPhone = (app.container.backend as FakeBackendApi).newPhone
        val link = Uri.parse(PairingCode.ADDRESS + PairingCode(newPhone.publicKey).digits)
        ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW, link).setClass(app, MainActivity::class.java)).use {
            it.recreate()
            compose.onNodeWithText("Send your messages to this phone?").assertDoesNotExist()
            compose.onNodeWithContentDescription("Sign in with Google").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Send your messages to this phone?"), 10_000)
        }
    }
}
