package codes.thisguy.apps.flarephone.ui.keypad

import org.junit.Assert.assertEquals
import org.junit.Test

class DialledTest {
    private fun type(keys: String) = keys.fold("", String::dial)

    @Test
    fun `digits, star and pound append in order, anything else is ignored`() {
        assertEquals("415*#0", type("415*#0"))
        assertEquals("12", type("1a 2-"))
    }

    @Test
    fun `plus only comes first`() {
        assertEquals("+1", type("+1+"))
    }

    @Test
    fun `input is capped`() {
        assertEquals(MAX_DIALLED, type("1".repeat(MAX_DIALLED + 10)).length)
    }

    @Test
    fun `a formatted number is cleaned and loses its post-dial digits`() {
        assertEquals("+14155550123", dialled("+1 (415) 555-0123"))
        assertEquals("+18005551212", dialled("+1 800 555 1212,,1234#"))
        assertEquals("+18005551212", dialled("+18005551212;1234"))
    }
}
