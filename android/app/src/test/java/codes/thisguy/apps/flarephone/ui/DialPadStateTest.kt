package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.ui.keypad.DialPadAction
import codes.thisguy.apps.flarephone.ui.keypad.DialPadState
import codes.thisguy.apps.flarephone.ui.keypad.reduce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialPadStateTest {
    private fun type(keys: String, from: DialPadState = DialPadState()) =
        keys.fold(from) { state, key -> state.reduce(DialPadAction.Key(key)) }

    @Test
    fun `keys append in order`() {
        assertEquals("415*#0", type("415*#0").digits)
    }

    @Test
    fun `non dial characters are ignored`() {
        assertEquals("12", type("1a 2-").digits)
    }

    @Test
    fun `long press zero gives plus only at the start`() {
        val plus = DialPadState().reduce(DialPadAction.LongPressZero)
        assertEquals("+", plus.digits)
        assertEquals("+0", plus.reduce(DialPadAction.LongPressZero).digits)
        assertEquals("10", type("1").reduce(DialPadAction.LongPressZero).digits)
    }

    @Test
    fun `plus is rejected after the first position`() {
        assertEquals("+1", type("+1+").digits)
    }

    @Test
    fun `backspace removes the last key and is safe when empty`() {
        assertEquals("12", type("123").reduce(DialPadAction.Backspace).digits)
        assertEquals("", DialPadState().reduce(DialPadAction.Backspace).digits)
    }

    @Test
    fun `clear empties the input`() {
        assertEquals(DialPadState(), type("123").reduce(DialPadAction.Clear))
    }

    @Test
    fun `replace sanitises formatted numbers`() {
        val state = type("999").reduce(DialPadAction.Replace("+1 (415) 555-0123"))
        assertEquals("+14155550123", state.digits)
    }

    @Test
    fun `replace drops post-dial digits`() {
        assertEquals("+18005551212", DialPadState().reduce(DialPadAction.Replace("+1 800 555 1212,,1234#")).digits)
        assertEquals("+18005551212", DialPadState().reduce(DialPadAction.Replace("+18005551212;1234")).digits)
    }

    @Test
    fun `input is capped`() {
        val state = type("1".repeat(DialPadState.MAX_LENGTH + 10))
        assertEquals(DialPadState.MAX_LENGTH, state.digits.length)
    }

    @Test
    fun `can call only with at least one digit`() {
        assertFalse(DialPadState().canCall)
        assertFalse(type("+").canCall)
        assertFalse(type("*#").canCall)
        assertTrue(type("+4").canCall)
    }
}
