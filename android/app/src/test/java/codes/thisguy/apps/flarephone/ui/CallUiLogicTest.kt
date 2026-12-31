package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.telecom.AudioRoute
import codes.thisguy.apps.flarephone.telecom.AudioRouteType
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.call.quickRouteToggle
import codes.thisguy.apps.flarephone.ui.call.usesProximitySensor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CallUiLogicTest {
    private val earpiece = AudioRoute("e", "Phone", AudioRouteType.EARPIECE)
    private val speaker = AudioRoute("s", "Speaker", AudioRouteType.SPEAKER)
    private val bluetooth = AudioRoute("b", "Buds", AudioRouteType.BLUETOOTH)

    @Test
    fun `speaker button toggles between two routes`() {
        assertEquals("s", quickRouteToggle(earpiece, listOf(earpiece, speaker)))
        assertEquals("e", quickRouteToggle(speaker, listOf(earpiece, speaker)))
        assertEquals("s", quickRouteToggle(null, listOf(earpiece, speaker)))
    }

    @Test
    fun `speaker button opens the picker when there is a real choice`() {
        assertNull(quickRouteToggle(earpiece, listOf(earpiece, speaker, bluetooth)))
        assertNull(quickRouteToggle(earpiece, listOf(earpiece, bluetooth)))
        assertNull(quickRouteToggle(speaker, listOf(speaker)))
    }

    @Test
    fun `screen goes off at the ear from dialling on, only on the earpiece`() {
        fun call(phase: CallPhase, route: AudioRoute?) =
            CallUiState("c1", CallDirection.OUTBOUND, "line", "+12025550101", null, phase, currentRoute = route)
        assertEquals(
            listOf(CallPhase.DIALING, CallPhase.CONNECTING, CallPhase.ACTIVE),
            CallPhase.entries.filter { usesProximitySensor(call(it, earpiece)) },
        )
        assertFalse(usesProximitySensor(call(CallPhase.ACTIVE, speaker)))
        assertFalse(usesProximitySensor(call(CallPhase.ACTIVE, earpiece).copy(held = true)))
        assertFalse(usesProximitySensor(null))
    }
}
