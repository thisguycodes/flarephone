package codes.thisguy.apps.flarephone.telecom

import android.Manifest
import android.app.Application
import android.app.role.RoleManager
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CallingSetupTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val session = FakeSession()

    @Before
    fun allowEverything() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `ready with every permission`() {
        assertTrue(CallingSetup(app, session).isReady())
    }

    @Test
    fun `each missing permission closes the gate, also when it is taken away later`() {
        val setup = CallingSetup(app, session)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(setup.isReady())

        allowEverything()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(setup.isReady())

        allowEverything()
        assertTrue(setup.isReady())
    }

    @Test
    fun `not ready while signed out or without a token`() {
        session.state.value = session.loggedIn.copy(signInAgain = true)
        assertFalse(CallingSetup(app, session).isReady())
        session.state.value = SessionState.LoggedOut
        assertFalse(CallingSetup(app, session).isReady())
    }

    @Test
    fun `offered in the Phone app with the role and every permission`() {
        val setup = CallingSetup(app, session)
        assertFalse(setup.isOfferedInPhoneApp())
        shadowOf(app.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_CALL_REDIRECTION)
        assertFalse(setup.isOfferedInPhoneApp())
        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE)
        assertTrue(setup.isOfferedInPhoneApp())
        for (permission in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)) {
            shadowOf(app).denyPermissions(permission)
            assertFalse(setup.isOfferedInPhoneApp())
            shadowOf(app).grantPermissions(permission)
        }
    }

    @Test
    fun `an emergency number is handed to Telecom, if the user allows that`() {
        val setup = CallingSetup(app, session)
        val telecom = shadowOf(app.getSystemService(TelecomManager::class.java))
        assertFalse(setup.openEmergencyDialer("112"))
        assertTrue(telecom.allOutgoingCalls.isEmpty())
        // Calls of this app do not need it.
        assertTrue(setup.isReady())

        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE)
        assertTrue(setup.openEmergencyDialer("112"))
        assertEquals("tel:112", telecom.allOutgoingCalls.single().address.toString())
    }
}
