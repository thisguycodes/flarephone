package codes.thisguy.apps.flarephone.media

import codes.thisguy.apps.flarephone.backend.IceServer
import kotlinx.coroutines.flow.StateFlow

enum class MediaConnectionState { NEW, CONNECTING, CONNECTED, DISCONNECTED, FAILED, CLOSED }

/**
 * WebRTC media for exactly one call. Sessions are named PeerConnections: the app creates the
 * "publish" session itself; the backend may offer further sessions, each once, through
 * [acceptRemoteOffer].
 *
 * Implementations must not touch AudioManager routing (setCommunicationDevice, startBluetoothSco,
 * speakerphone): Android Telecom owns routing.
 */
interface MediaEngine {
    /** Aggregate connection state across sessions. */
    val state: StateFlow<MediaConnectionState>

    /**
     * Creates [session] with a sendonly Opus microphone track and returns the local SDP offer.
     * Requires RECORD_AUDIO.
     */
    suspend fun createPublishOffer(session: String, iceServers: List<IceServer>): String

    /** Applies the backend's answer to the offer from [createPublishOffer]. */
    suspend fun setPublishAnswer(session: String, sdpAnswer: String)

    /**
     * Creates [session] from the backend's offer and returns the local SDP answer. Remote audio
     * starts playing once connected.
     */
    suspend fun acceptRemoteOffer(session: String, sdpOffer: String, iceServers: List<IceServer>): String

    /** Mutes/unmutes the microphone. While muted, silence is sent. */
    fun setMicrophoneEnabled(enabled: Boolean)

    /** Enables/disables playback of all remote audio tracks (used for hold). */
    fun setRemoteAudioEnabled(enabled: Boolean)

    /** Releases everything. Idempotent. */
    fun close()

    companion object {
        const val PUBLISH_SESSION = "publish"
    }
}

fun interface MediaEngineFactory {
    fun create(): MediaEngine
}
