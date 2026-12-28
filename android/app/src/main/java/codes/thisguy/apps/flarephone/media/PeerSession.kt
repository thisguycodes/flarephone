package codes.thisguy.apps.flarephone.media

import codes.thisguy.apps.flarephone.backend.IceServer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

internal class SdpException(message: String) : RuntimeException(message)

internal fun List<IceServer>.toRtcIceServers(): List<PeerConnection.IceServer> =
    mapNotNull { server ->
        val urls = server.urls.filter { it.isNotBlank() }
        if (urls.isEmpty()) return@mapNotNull null
        PeerConnection.IceServer.builder(urls)
            .setUsername(server.username.orEmpty())
            .setPassword(server.credential.orEmpty())
            .createIceServer()
    }

/**
 * One PeerConnection. Local candidates are never signalled: the SFU is publicly reachable and learns
 * the device's addresses from its connectivity checks. Apart from [state], use only from the WebRTC
 * thread ([WebRtcRuntime.dispatcher]).
 */
internal class PeerSession(
    factory: PeerConnectionFactory,
    iceServers: List<IceServer>,
    private val tag: String,
    private val onStateChanged: () -> Unit = {},
) {
    @Volatile
    var state: MediaConnectionState = MediaConnectionState.NEW
        private set

    // Callbacks arrive on libwebrtc's signaling thread: they only record state, never call back in.
    private val observer = object : PeerConnection.Observer {
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            state = newState.toMediaState()
            onStateChanged()
        }

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    val pc: PeerConnection = factory.createPeerConnection(
        PeerConnection.RTCConfiguration(iceServers.toRtcIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Networks that appear during the call are tried without a new negotiation, so the call
            // moves between Wi-Fi and mobile data by itself; WebRTC picks the network.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        },
        observer,
    ) ?: throw IllegalStateException("PeerConnection could not be created for $tag")

    suspend fun createOffer(): String = setLocal()

    suspend fun setRemoteAnswer(sdp: String) = setRemote(SessionDescription(SessionDescription.Type.ANSWER, sdp))

    /** [onRemoteApplied] runs once the offer's tracks exist and before any answer is produced. */
    suspend fun answer(sdpOffer: String, onRemoteApplied: () -> Unit = {}): String {
        setRemote(SessionDescription(SessionDescription.Type.OFFER, sdpOffer))
        onRemoteApplied()
        return setLocal()
    }

    fun setRemoteAudioEnabled(enabled: Boolean) {
        // Receiver wrappers belong to the PeerConnection and are refreshed by each getReceivers().
        for (receiver in pc.receivers) {
            val track = receiver.track() ?: continue
            if (track.kind() == MediaStreamTrack.AUDIO_TRACK_KIND) track.setEnabled(enabled)
        }
    }

    fun dispose() {
        pc.dispose()
        state = MediaConnectionState.CLOSED
    }

    /** WebRTC creates the offer or answer itself. */
    private suspend fun setLocal(): String {
        pc.awaitSet("setLocalDescription") { setLocalDescription(it) }
        return pc.localDescription.description
    }

    private suspend fun setRemote(description: SessionDescription) =
        pc.awaitSet("setRemoteDescription") { setRemoteDescription(it, description) }

    private suspend fun PeerConnection.awaitSet(what: String, call: PeerConnection.(SdpObserver) -> Unit) =
        suspendCancellableCoroutine<Unit> { continuation ->
            call(object : SdpObserver {
                override fun onSetSuccess() = continuation.resume(Unit)
                override fun onSetFailure(error: String?) =
                    continuation.resumeWithException(SdpException("$what failed: $error"))

                override fun onCreateSuccess(description: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            })
        }
}
