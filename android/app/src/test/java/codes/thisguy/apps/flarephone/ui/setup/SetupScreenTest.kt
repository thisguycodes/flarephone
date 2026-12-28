package codes.thisguy.apps.flarephone.ui.setup

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LineCapabilities
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SetupScreenTest {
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

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val line = Line("l1", "+12025550101", "US", "Work", LineCapabilities(voice = true, sms = true, mms = true))
    private val session = object : SessionRepository {
        override val state = MutableStateFlow<SessionState>(SessionState.LoggedIn(Account("u", "User", listOf(line)), "l1"))
        override val selectedLine: Line? = line
        override suspend fun login(username: String, password: String) = Unit
        override suspend fun logout() = Unit
        override suspend fun refreshAccount() = Unit
        override suspend fun selectLine(lineId: String) = Unit
    }
    private lateinit var setup: CallingSetup
    private var closed = false

    private fun show(microphone: Boolean = false, notifications: Boolean = false) {
        if (microphone) shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        if (notifications) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        setup = CallingSetup(app, session).also { it.refresh() }
        compose.setContent { FlarephoneTheme { SetupScreen(setup, onClose = { closed = true }) } }
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    @Test
    fun `each permission button requests its permission`() {
        show()
        tap("Allow microphone")
        val request = shadowOf(compose.activity).lastRequestedPermission
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), request.requestedPermissions)
        assertEquals(SetupStep.entries, setup.status.value.openSteps())
    }

    @Test
    fun `opens the app settings when Android no longer prompts`() {
        show()
        tap("Allow microphone")
        refuseLastRequest()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
    }

    @Test
    fun `a refused prompt leads nowhere`() {
        show()
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, true)
        tap("Allow microphone")
        // The second refusal: Android will not prompt again.
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, false)
        refuseLastRequest()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    private fun refuseLastRequest() {
        // Launching the prompt is itself recorded as a started activity.
        shadowOf(compose.activity).clearNextStartedActivities()
        val request = shadowOf(compose.activity).lastRequestedPermission
        compose.runOnUiThread {
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions,
                IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
            )
        }
        compose.waitForIdle()
    }

    @Test
    fun `finishes once every step is done`() {
        show(microphone = true)
        assertEquals(listOf(SetupStep.NOTIFICATIONS), setup.status.value.openSteps())
        compose.onNodeWithText("Done").assertDoesNotExist()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        compose.runOnIdle { setup.refresh() }
        compose.onNodeWithText("Allow notifications").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        assertTrue(closed)
    }
}
