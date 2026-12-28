package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.app.Application
import android.content.Intent
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CallingSetupTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val session = object : SessionRepository {
        override val state = MutableStateFlow<SessionState>(SessionState.LoggedIn(Account("u", "User", emptyList()), null))
        override val selectedLine: Line? = null
        override suspend fun login(username: String, password: String) = Unit
        override suspend fun logout() = Unit
        override suspend fun refreshAccount() = Unit
        override suspend fun selectLine(lineId: String) = Unit
    }

    @Before
    fun allowEverything() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `ready with every step done`() {
        val setup = CallingSetup(app, session)
        assertEquals(SetupStatus(microphone = true, notifications = true), setup.status.value)
        assertTrue(setup.isReady())
    }

    @Test
    fun `each missing step closes the gate, also when it is taken away later`() {
        val setup = CallingSetup(app, session)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(setup.isReady())
        assertFalse(setup.status.value.microphone)

        allowEverything()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(setup.isReady())
        assertFalse(setup.status.value.notifications)

        allowEverything()
        assertTrue(setup.isReady())
    }

    @Test
    fun `not ready while signed out`() {
        session.state.value = SessionState.LoggedOut
        assertFalse(CallingSetup(app, session).isReady())
    }

    @Test
    fun `an emergency number goes to the dialer of the phone, if there is one`() {
        val setup = CallingSetup(app, session)
        assertNull(setup.emergencyDialer("112"))

        shadowOf(app.getSystemService(TelecomManager::class.java)).setSystemDialerPackage("com.example.dialer")
        val intent = setup.emergencyDialer("112")!!
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel:112", intent.dataString)
        assertEquals("com.example.dialer", intent.`package`)
    }
}
