package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import android.telecom.CallRedirectionService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.TestApplication
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.ui.MainActivity
import codes.thisguy.apps.flarephone.ui.call.CallChoiceActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowUserManager

/** Records what Telecom is told. */
@Implements(CallRedirectionService::class)
class AnswerShadow : ShadowService() {
    val answers = mutableListOf<String>()

    @Implementation
    fun placeCallUnmodified() {
        answers += "unmodified"
    }

    @Implementation
    fun cancelCall() {
        // The screen has to be there before: afterwards Android would not let the app open it.
        answers += "cancel after ${shadowOf(RuntimeEnvironment.getApplication()).peekNextStartedActivity()?.component?.className}"
    }
}

/** Calls dialled in the phone's own Phone app, in the whole app against the mock backend. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, shadows = [AnswerShadow::class])
class CallRedirectionTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val session = app.container.session
    private val sim = PhoneAccountHandle(ComponentName("com.android.phone", "Sim"), "1")
    private val number = tel("2025550142")
    /** What Flarephone calls for it. */
    private val called = tel("+12025550142")
    private var network = "us"
        set(value) {
            field = value
            shadowOf(app.getSystemService(TelephonyManager::class.java)).setNetworkCountryIso(value)
        }
    private val role = shadowOf(app.getSystemService(RoleManager::class.java))
    private val placedWithSim get() = shadowOf(app.getSystemService(TelecomManager::class.java)).allOutgoingCalls

    private val permissions =
        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.CALL_PHONE)

    @Before
    fun signIn() = runBlocking {
        installInertWorkManager(app)
        network = "us"
        shadowOf(app).grantPermissions(*permissions)
        role.addHeldRole(RoleManager.ROLE_CALL_REDIRECTION)
        session.login(GoogleAccount.idToken(app))
        assertTrue(app.container.sync.run())
        await { it.line != null }
    }

    private fun await(condition: (SessionState.LoggedIn) -> Boolean) {
        runBlocking { withTimeout(5_000) { session.state.first { it is SessionState.LoggedIn && condition(it) } } }
    }

    private fun setAlways() {
        session.setAlwaysFlarephone(true)
        await { it.alwaysFlarephone }
    }

    private fun tel(number: String) = Uri.fromParts("tel", number, null)

    /** What Telecom is told about a call, and the screen that opens. */
    private fun dial(number: Uri = this.number, mayAsk: Boolean = true): Pair<String, Intent?> {
        val service = Robolectric.buildService(CallRedirection::class.java).create().get()
        // As Telecom does it.
        val handle = PhoneNumberUtils.formatNumberToE164(number.schemeSpecificPart, network)?.let(::tel) ?: number
        service.onPlaceCall(handle, number, sim, mayAsk)
        return Shadow.extract<AnswerShadow>(service).answers.single() to shadowOf(app).nextStartedActivity
    }

    private fun assertLeftToTheSim(number: Uri = this.number, mayAsk: Boolean = true) =
        assertEquals("unmodified" to null, dial(number, mayAsk))

    private fun simOf(extras: Intent) = extras.getParcelableExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle::class.java)

    @Test
    fun `the question opens, then the call is cancelled`() {
        val (answer, screen) = dial()
        assertEquals(ASKED, answer)
        assertEquals(called to sim, screen!!.data to simOf(screen))
        assertEquals(number, screen.getParcelableExtra(AppIntents.EXTRA_DIALLED, Uri::class.java))
    }

    @Test
    fun `always Flarephone starts the call without the question, also where none is possible`() {
        setAlways()
        for (mayAsk in listOf(true, false)) {
            val (answer, screen) = dial(mayAsk = mayAsk)
            assertEquals(CALLED to called, answer to screen!!.data)
        }
    }

    @Test
    fun `without always, a call in the car goes on with the SIM`() = assertLeftToTheSim(mayAsk = false)

    @Test
    fun `a number is read in the country of the network, not of the line`() {
        setAlways()
        // Each would also be a number in the country of the line, but of somebody else.
        for ((country, dialled, number) in listOf(
            Triple("in", "9845012345", "+919845012345"),
            Triple("mx", "5512345678", "+525512345678"),
        )) {
            network = country
            assertEquals(CALLED to tel(number), dial(tel(dialled)).let { (answer, screen) -> answer to screen!!.data })
        }
        // Without a network nobody knows.
        network = ""
        assertLeftToTheSim()
        assertEquals(CALLED, dial(called).first)
        // A short code, which Telecom takes for a number.
        network = "au"
        assertEquals("+61131226", PhoneNumberUtils.formatNumberToE164("131226", network))
        assertLeftToTheSim(tel("131226"))
    }

    @Test
    fun `what Flarephone cannot call goes on with the SIM`() {
        setAlways()
        for (other in listOf("", "555", "12345", "*100#", "#31#2025550142")) assertLeftToTheSim(tel(other))
        assertLeftToTheSim(Uri.fromParts("voicemail", "2025550142", null))
        assertLeftToTheSim(Uri.fromParts("sip", "2025550142", null))
    }

    @Test
    fun `while Flarephone cannot place a call, every call goes on with the SIM`() {
        setAlways()
        for (permission in permissions) {
            shadowOf(app).denyPermissions(permission)
            assertLeftToTheSim()
            shadowOf(app).grantPermissions(permission)
        }
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        assertLeftToTheSim()
        keyguard.setKeyguardLocked(false)
        val screen = shadowOf(app.getSystemService(PowerManager::class.java))
        screen.setIsInteractive(false)
        assertLeftToTheSim()
        screen.setIsInteractive(true)
        assertEquals(CALLED, dial().first)

        val ringing = QueueItem.CallStarted("c1", "line-1", CallDirection.INBOUND, "+12025550101", startedAt = 0)
        runBlocking { app.container.callManager.onIncomingCall(ringing, null) }
        assertLeftToTheSim()
        app.container.callManager.active!!.hangup()
        assertEquals(CALLED, dial().first)

        app.container.identity.replace(app.container.identity.token.value!!, null)
        await { it.signInAgain }
        assertLeftToTheSim()
    }

    private fun choose(button: String) {
        ActivityScenario.launch<CallChoiceActivity>(dial().second!!).use { screen ->
            compose.onNodeWithText("Call +1 202-555-0142").assertExists()
            shadowOf(app).clearNextStartedActivities()
            compose.onNodeWithText(button).performClick()
            compose.waitForIdle()
            screen.onActivity { assertTrue(it.isFinishing) }
        }
    }

    @Test
    fun `the SIM places the same call with the same SIM, and that call is not asked about again`() {
        choose("SIM")
        val placed = placedWithSim.single()
        assertEquals(number, placed.address)
        assertEquals(sim, placed.extras.getParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle::class.java))
        assertNull(shadowOf(app).nextStartedActivity)

        assertLeftToTheSim()
        // The next one is a new call.
        assertEquals(ASKED, dial().first)
    }

    @Test
    fun `another number after the SIM was chosen is asked about`() {
        choose("SIM")
        assertEquals(ASKED, dial(tel("2025550143")).first)
        assertEquals(ASKED, dial().first)
    }

    @Test
    fun `Flarephone and always Flarephone place the call, and only the latter is remembered`() {
        for ((button, remembered) in listOf("Flarephone" to false, "Always use Flarephone" to true)) {
            choose(button)
            val call = shadowOf(app).nextStartedActivity
            assertEquals(AppIntents.PLACE_CALL to called, call.component?.className to call.data)
            await { it.alwaysFlarephone == remembered }
        }
        assertTrue(placedWithSim.isEmpty())
    }

    @Test
    fun `going back places no call`() {
        ActivityScenario.launch<CallChoiceActivity>(dial().second!!).use { screen ->
            shadowOf(app).clearNextStartedActivities()
            compose.onNodeWithText("SIM").assertExists()
            // The question has a window of its own, which gets the key.
            screen.onActivity { @Suppress("DEPRECATION") ShadowDialog.getLatestDialog().onBackPressed() }
            compose.waitForIdle()
            screen.onActivity { assertTrue(it.isFinishing) }
        }
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(placedWithSim.isEmpty())
    }

    @Test
    fun `only the system reaches the service, and no other app the screens`() {
        val service = app.packageManager
            .queryIntentServices(Intent(CallRedirectionService.SERVICE_INTERFACE).setPackage(app.packageName), 0).single().serviceInfo
        assertEquals(CallRedirection::class.java.name, service.name)
        assertEquals("android.permission.BIND_CALL_REDIRECTION_SERVICE", service.permission)
        for (name in listOf(AppIntents.PLACE_CALL, AppIntents.CALL_CHOICE_ACTIVITY)) {
            assertFalse(app.packageManager.getActivityInfo(ComponentName(app, name), 0).exported)
        }
    }

    private val offer get() = compose.onNodeWithText("Offer Flarephone")
    private val always get() = compose.onNodeWithText("Always use Flarephone")

    private fun inSettings(test: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use {
        compose.onNodeWithText("Settings").performClick()
        always.performScrollTo()
        test(it)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the settings show what the user has chosen in Android's`() {
        role.removeHeldRole(RoleManager.ROLE_CALL_REDIRECTION)
        inSettings { screen ->
            offer.assertIsOff()
            always.assertIsNotEnabled()
            offer.performClick()
            compose.waitForIdle()
            screen.onActivity { assertEquals("android.app.role.action.REQUEST_ROLE", shadowOf(it).nextStartedActivity.action) }

            screen.moveToState(Lifecycle.State.STARTED)
            role.addHeldRole(RoleManager.ROLE_CALL_REDIRECTION)
            screen.moveToState(Lifecycle.State.RESUMED)
            offer.assertIsOn()
            always.assertIsEnabled().assertIsOff().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Always use Flarephone") and isOn(), 5_000)
            await { it.alwaysFlarephone }

            offer.performClick()
            compose.waitForIdle()
            screen.onActivity { assertEquals(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, shadowOf(it).nextStartedActivity.action) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `without one of the permissions the offer is off, and Android asks for them first`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        inSettings { screen ->
            fun answerPermission() = screen.onActivity {
                val asked = shadowOf(it).lastRequestedPermission
                it.onRequestPermissionsResult(
                    asked.requestCode, asked.requestedPermissions, IntArray(asked.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
                )
            }
            // The one after the sign-in.
            answerPermission()
            offer.assertIsOff()
            screen.onActivity { shadowOf(it).clearNextStartedActivities() }
            offer.performClick()
            compose.waitForIdle()
            screen.onActivity {
                assertEquals(permissions.toList(), shadowOf(it).lastRequestedPermission.requestedPermissions.toList())
            }
            answerPermission()
            val message = hasText("microphone, notifications and phone", substring = true)
            compose.waitUntilAtLeastOneExists(message, 5_000)
            offer.assertIsOff()
            // Closed while it shows, it would keep the next test class from drawing.
            compose.waitUntilDoesNotExist(message, 10_000)
        }
    }

    @Test
    fun `in another profile, such as private space, the offer cannot be turned on`() {
        shadowOf(app.getSystemService(UserManager::class.java)).addUser(0, "", ShadowUserManager.FLAG_PROFILE)
        inSettings {
            compose.onNodeWithText("Only possible in the personal profile.").assertExists()
            offer.assertIsNotEnabled()
            always.assertIsNotEnabled()
        }
    }

    private companion object {
        const val ASKED = "cancel after ${AppIntents.CALL_CHOICE_ACTIVITY}"
        const val CALLED = "cancel after ${AppIntents.PLACE_CALL}"
    }
}
