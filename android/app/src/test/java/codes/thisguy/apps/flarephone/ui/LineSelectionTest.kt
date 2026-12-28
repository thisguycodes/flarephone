package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LineCapabilities
import codes.thisguy.apps.flarephone.data.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineSelectionTest {
    @Test
    fun `line selection prefers the selected line when capable`() {
        val voice = Line("v", "+12025550101", "US", "Voice", LineCapabilities(voice = true, sms = false, mms = false))
        val text = Line("t", "+12025550102", "US", "Text", LineCapabilities(voice = false, sms = true, mms = true))
        val both = Line("b", "+12025550103", "US", "Both", LineCapabilities(voice = true, sms = true, mms = false))
        val account = Account("u", "User", listOf(voice, text, both))

        assertEquals(both, SessionState.LoggedIn(account, "b").lineFor(LineUse.VOICE))
        assertEquals(voice, SessionState.LoggedIn(account, "t").lineFor(LineUse.VOICE))
        assertEquals(text, SessionState.LoggedIn(account, "v").lineFor(LineUse.TEXT))
        assertEquals(voice, SessionState.LoggedIn(account, null).lineFor(LineUse.VOICE))
        assertNull(SessionState.LoggedIn(account.copy(lines = listOf(voice)), "v").lineFor(LineUse.TEXT))
        assertNull(SessionState.LoggedOut.lineFor(LineUse.VOICE))
    }
}
