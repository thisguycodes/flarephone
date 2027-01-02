package codes.thisguy.apps.flarephone.ui.keypad

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.TestApplication
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class)
class KeypadScreenTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    /** The host activity is not in the app's manifest. */
    private val host = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(host).around(compose)

    @Test
    fun `keys pressed before the screen is drawn again all count`() {
        var number by mutableStateOf("12")
        var called = ""
        compose.setContent {
            FlarephoneTheme { KeypadScreen(number, onChange = { number = it(number) }, onCall = { called = number }) }
        }
        val presses = listOf("3", "4", "Call").map { label ->
            compose.onNodeWithContentDescription(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        }
        compose.runOnUiThread { presses.forEach { it() } }
        assertEquals("1234", number)
        assertEquals("1234", called)
    }
}
