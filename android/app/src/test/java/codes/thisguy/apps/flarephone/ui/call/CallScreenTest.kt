package codes.thisguy.apps.flarephone.ui.call

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CallScreenTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    /** The host activity is not in the app's manifest. */
    private val host = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(host).around(compose)

    private fun show(phase: CallPhase, held: Boolean = false, number: String = "+12025550101", name: String? = "Ada") = compose.setContent {
        FlarephoneTheme {
            CallScreen(
                CallUiState("c1", CallDirection.INBOUND, "line", number, name, phase, held = held),
                CallActions({}, {}, {}, {}, {}, {}),
            )
        }
    }

    @Test
    fun `the keypad is available only while the call is active`() {
        show(CallPhase.ACTIVE)
        compose.onNodeWithContentDescription("Keypad").assertIsEnabled()
    }

    @Test
    fun `a held call can be resumed but takes no digits`() {
        show(CallPhase.ACTIVE, held = true)
        compose.onNodeWithContentDescription("Resume").assertIsEnabled()
        compose.onNodeWithContentDescription("Keypad").assertIsNotEnabled()
    }

    @Test
    fun `the keypad says when tones do not work`() {
        var call by mutableStateOf(CallUiState("c1", CallDirection.OUTBOUND, "line", "+12025550101", "Ada", CallPhase.ACTIVE))
        compose.setContent {
            FlarephoneTheme { CallScreen(call, CallActions({}, {}, {}, {}, {}, onDtmf = { call = call.copy(dtmfSupported = false) })) }
        }
        compose.onNodeWithContentDescription("Keypad").performClick()
        compose.onNodeWithText("5", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Keypad tones don't work in this call.").assertIsDisplayed()
    }

    @Test
    fun `a withheld caller id is shown as unknown caller`() {
        show(CallPhase.RINGING, number = "", name = null)
        compose.onNodeWithText("Unknown caller").assertIsDisplayed()
    }
}
