package codes.thisguy.apps.flarephone.media

import kotlinx.coroutines.flow.StateFlow

/**
 * WebRTC media for exactly one call, on two PeerConnections: the app offers the one that carries the
 * microphone (publish), the backend offers the one that carries the caller (subscribe), each once.
 *
 * Implementations must not touch AudioManager routing (setCommunicationDevice, startBluetoothSco,
 * speakerphone): Android Telecom owns routing.
 */
interface MediaEngine {
    /** Whether every connection there is so far is up, since losing either direction makes a call unusable. */
    val connected: StateFlow<Boolean>

    /** Opens the microphone (requires RECORD_AUDIO) and returns the SDP offer of a sendonly Opus track. */
    suspend fun createPublishOffer(): String

    /** Applies the backend's answer to the offer from [createPublishOffer]. */
    suspend fun setPublishAnswer(sdpAnswer: String)

    /** Returns the SDP answer to the backend's offer. Remote audio starts playing once connected. */
    suspend fun acceptRemoteOffer(sdpOffer: String): String

    /** Mutes/unmutes the microphone. While muted, silence is sent. */
    fun setMicrophoneEnabled(enabled: Boolean)

    /** Enables/disables playback of the remote audio (used for hold). */
    fun setRemoteAudioEnabled(enabled: Boolean)

    /** Releases everything. Idempotent. */
    fun close()
}
