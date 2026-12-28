package codes.thisguy.apps.flarephone.media

import android.content.Context
import codes.thisguy.apps.flarephone.backend.IceServer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaConstraints
import org.webrtc.RtpTransceiver

class WebRtcMediaEngineFactory(context: Context) : MediaEngineFactory {
    private val appContext = context.applicationContext

    override fun create(): MediaEngine = WebRtcMediaEngine(appContext)
}

/**
 * [MediaEngine] on libwebrtc. Audio mode and routing are deliberately left alone: Telecom owns them
 * (see [WebRtcRuntime]). A session that fails to negotiate stays until [close]: the call fails with it.
 */
internal class WebRtcMediaEngine(private val context: Context) : MediaEngine {
    private val ops = SerialOps("MediaEngine")
    private val stateLock = Any()
    private val _state = MutableStateFlow(MediaConnectionState.NEW)
    override val state: StateFlow<MediaConnectionState> = _state.asStateFlow()

    // Written on the WebRTC thread only; read from libwebrtc's signaling thread for state folding.
    private val sessions = ConcurrentHashMap<String, PeerSession>()

    // WebRTC thread only.
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null

    @Volatile private var microphoneEnabled = true
    @Volatile private var remoteAudioEnabled = true

    override suspend fun createPublishOffer(session: String, iceServers: List<IceServer>): String = ops.run {
        val peer = newSession(session, iceServers)
        // The audio module outlives the call, and with it the mute of the previous one.
        WebRtcRuntime.setMicrophoneMuted(!microphoneEnabled)
        peer.pc.addTransceiver(
            microphoneTrack(),
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(STREAM_ID)),
        ) ?: throw IllegalStateException("Could not add the microphone to session '$session'")
        peer.createOffer()
    }

    override suspend fun setPublishAnswer(session: String, sdpAnswer: String) = ops.run {
        val peer = checkNotNull(sessions[session]) { "Unknown media session '$session'" }
        peer.setRemoteAnswer(sdpAnswer)
    }

    override suspend fun acceptRemoteOffer(session: String, sdpOffer: String, iceServers: List<IceServer>): String = ops.run {
        val peer = newSession(session, iceServers)
        peer.answer(sdpOffer) { peer.setRemoteAudioEnabled(remoteAudioEnabled) }
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        ops.post { WebRtcRuntime.setMicrophoneMuted(!microphoneEnabled) }
    }

    override fun setRemoteAudioEnabled(enabled: Boolean) {
        remoteAudioEnabled = enabled
        ops.post { sessions.values.forEach { it.setRemoteAudioEnabled(remoteAudioEnabled) } }
    }

    override fun close() {
        val closing = ops.close {
            sessions.values.toList().forEach { it.dispose() }
            sessions.clear()
            micTrack?.dispose()
            micSource?.dispose()
        }
        if (closing) synchronized(stateLock) { _state.value = MediaConnectionState.CLOSED }
    }

    private fun newSession(name: String, iceServers: List<IceServer>): PeerSession {
        check(!sessions.containsKey(name)) { "Media session '$name' already exists" }
        return PeerSession(WebRtcRuntime.factory(context), iceServers, name, ::publishState).also {
            sessions[name] = it
            publishState()
        }
    }

    private fun microphoneTrack(): AudioTrack {
        val factory = WebRtcRuntime.factory(context)
        val source = factory.createAudioSource(MediaConstraints()).also { micSource = it }
        return factory.createAudioTrack(MIC_TRACK_ID, source).also { micTrack = it }
    }

    private fun publishState() {
        synchronized(stateLock) {
            if (!ops.isClosed) _state.value = aggregateMediaState(sessions.values.map { it.state })
        }
    }

    private companion object {
        const val STREAM_ID = "flarephone"
        const val MIC_TRACK_ID = "mic"
    }
}
