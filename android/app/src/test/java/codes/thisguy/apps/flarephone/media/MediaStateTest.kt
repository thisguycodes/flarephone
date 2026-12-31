package codes.thisguy.apps.flarephone.media

import codes.thisguy.apps.flarephone.media.MediaConnectionState.CLOSED
import codes.thisguy.apps.flarephone.media.MediaConnectionState.CONNECTED
import codes.thisguy.apps.flarephone.media.MediaConnectionState.CONNECTING
import codes.thisguy.apps.flarephone.media.MediaConnectionState.DISCONNECTED
import codes.thisguy.apps.flarephone.media.MediaConnectionState.FAILED
import codes.thisguy.apps.flarephone.media.MediaConnectionState.NEW
import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.PeerConnection

class MediaStateTest {
    @Test
    fun `no sessions is NEW`() {
        assertEquals(NEW, aggregateMediaState(emptyList()))
        assertEquals(NEW, aggregateMediaState(listOf(NEW, NEW)))
    }

    @Test
    fun `connected only when every session is connected`() {
        assertEquals(CONNECTED, aggregateMediaState(listOf(CONNECTED)))
        assertEquals(CONNECTED, aggregateMediaState(listOf(CONNECTED, CONNECTED)))
        assertEquals(CONNECTING, aggregateMediaState(listOf(CONNECTED, NEW)))
        assertEquals(CONNECTING, aggregateMediaState(listOf(CONNECTED, CONNECTING)))
        assertEquals(CONNECTING, aggregateMediaState(listOf(NEW, CONNECTING)))
    }

    @Test
    fun `worst session wins`() {
        assertEquals(DISCONNECTED, aggregateMediaState(listOf(CONNECTED, DISCONNECTED)))
        assertEquals(DISCONNECTED, aggregateMediaState(listOf(CONNECTING, DISCONNECTED)))
        assertEquals(FAILED, aggregateMediaState(listOf(CONNECTED, DISCONNECTED, FAILED)))
        assertEquals(FAILED, aggregateMediaState(listOf(CONNECTED, CLOSED)))
        assertEquals(CLOSED, aggregateMediaState(listOf(CLOSED, CLOSED)))
    }

    @Test
    fun `maps every PeerConnectionState by name`() {
        for (state in PeerConnection.PeerConnectionState.values()) {
            assertEquals(state.name, state.toMediaState().name)
        }
        assertEquals(NEW, (null as PeerConnection.PeerConnectionState?).toMediaState())
    }
}
