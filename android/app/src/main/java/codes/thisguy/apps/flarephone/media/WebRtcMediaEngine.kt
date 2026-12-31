package codes.thisguy.apps.flarephone.media

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaConstraints
import org.webrtc.RtpTransceiver

/**
 * [MediaEngine] on libwebrtc. Audio mode and routing are deliberately left alone: Telecom owns them
 * (see [WebRtcRuntime]). A connection that fails to negotiate stays until [close]: the call fails with it.
 */
class WebRtcMediaEngine(private val context: Context) : MediaEngine {
    private val ops = SerialOps("MediaEngine")
    private val _connected = MutableStateFlow(false)
    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    // Written on the WebRTC thread only; read from libwebrtc's signaling thread by publishState.
    @Volatile private var publish: PeerSession? = null
    @Volatile private var subscribe: PeerSession? = null

    // WebRTC thread only.
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null

    @Volatile private var microphoneEnabled = true
    @Volatile private var remoteAudioEnabled = true

    override suspend fun createPublishOffer(): String = ops.run {
        val peer = newPeer("publish").also { publish = it }
        // The audio module outlives the call, and with it the mute of the previous one.
        WebRtcRuntime.setMicrophoneMuted(!microphoneEnabled)
        peer.pc.addTransceiver(
            microphoneTrack(),
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(STREAM_ID)),
        ) ?: throw IllegalStateException("Could not add the microphone")
        peer.createOffer()
    }

    override suspend fun setPublishAnswer(sdpAnswer: String) = ops.run { checkNotNull(publish).setRemoteAnswer(sdpAnswer) }

    override suspend fun acceptRemoteOffer(sdpOffer: String): String = ops.run {
        val peer = newPeer("subscribe").also { subscribe = it }
        publishState()
        peer.answer(sdpOffer) { peer.setRemoteAudioEnabled(remoteAudioEnabled) }
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        ops.post { WebRtcRuntime.setMicrophoneMuted(!microphoneEnabled) }
    }

    override fun setRemoteAudioEnabled(enabled: Boolean) {
        remoteAudioEnabled = enabled
        ops.post { subscribe?.setRemoteAudioEnabled(remoteAudioEnabled) }
    }

    override fun close() {
        ops.close {
            publish?.dispose()
            subscribe?.dispose()
            micTrack?.dispose()
            micSource?.dispose()
        }
    }

    private fun newPeer(tag: String) = PeerSession(WebRtcRuntime.factory(context), tag, ::publishState)

    private fun microphoneTrack(): AudioTrack {
        val factory = WebRtcRuntime.factory(context)
        val source = factory.createAudioSource(MediaConstraints()).also { micSource = it }
        return factory.createAudioTrack(MIC_TRACK_ID, source).also { micTrack = it }
    }

    @Synchronized
    private fun publishState() {
        _connected.value = publish?.connected == true && subscribe?.connected != false
    }

    private companion object {
        const val STREAM_ID = "flarephone"
        const val MIC_TRACK_ID = "mic"
    }
}
