package codes.thisguy.apps.flarephone.media

import android.content.Context
import kotlinx.coroutines.delay
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaConstraints
import org.webrtc.RtpTransceiver

/**
 * In-process stand-in for the SFU, used only by the mock backend: one PeerConnection that receives
 * the app's "publish" session and one that offers a "subscribe" session back to it.
 *
 * Both ends live on the same PeerConnectionFactory and therefore share its single audio device
 * module, so received audio cannot be forwarded between the two connections without native glue.
 * Instead the subscribe side sends a track from a second microphone AudioSource: the user hears
 * their own microphone, which is enough to exercise the full media path (and hold, since the app
 * mutes that remote track). The audio received on the publish side is silenced so it is not played
 * a second time. Connectivity uses host candidates only, so the device needs an active network
 * interface (Wi-Fi or mobile) even though nothing leaves it.
 */
class LoopbackRemotePeer(context: Context) {
    private val appContext = context.applicationContext
    private val ops = SerialOps("LoopbackRemotePeer")

    // WebRTC thread only.
    private var publishPeer: PeerSession? = null
    private var subscribePeer: PeerSession? = null
    private var echoSource: AudioSource? = null
    private var echoTrack: AudioTrack? = null

    /** Answers the app's publish offer (recvonly, candidates included). */
    suspend fun answerPublishOffer(sdpOffer: String): String = ops.run {
        val peer = publishPeer ?: newPeer("loopback-publish").also { publishPeer = it }
        peer.answer(sdpOffer) { peer.setRemoteAudioEnabled(false) }
        peer.descriptionWithCandidate()
    }

    /** Offer with one sendonly audio track for the app to accept (candidates included). */
    suspend fun createSubscribeOffer(): String = ops.run {
        val peer = subscribePeer ?: newSubscribePeer()
        peer.createOffer()
        peer.descriptionWithCandidate()
    }

    suspend fun setSubscribeAnswer(sdpAnswer: String) = ops.run {
        val peer = checkNotNull(subscribePeer) { "createSubscribeOffer() has not been called" }
        peer.setRemoteAnswer(sdpAnswer)
    }

    /** Idempotent; safe from any thread and while a negotiation is in flight. */
    fun close() {
        ops.close {
            publishPeer?.dispose()
            publishPeer = null
            subscribePeer?.dispose()
            subscribePeer = null
            echoTrack?.dispose()
            echoTrack = null
            echoSource?.dispose()
            echoSource = null
        }
    }

    private fun newSubscribePeer(): PeerSession {
        val factory = WebRtcRuntime.factory(appContext)
        val peer = newPeer("loopback-subscribe")
        val source = factory.createAudioSource(MediaConstraints())
        val track = factory.createAudioTrack(ECHO_TRACK_ID, source)
        // Recorded in the fields first so close() releases them whatever happens next.
        subscribePeer = peer
        echoSource = source
        echoTrack = track
        peer.pc.addTransceiver(
            track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(STREAM_ID)),
        ) ?: throw IllegalStateException("Could not add the loopback track")
        return peer
    }

    /** Like a real SFU, this end must say where it is reachable: the app never signals its own candidates. */
    private suspend fun PeerSession.descriptionWithCandidate(): String {
        while ("a=candidate:" !in pc.localDescription.description) delay(20)
        return pc.localDescription.description
    }

    private fun newPeer(tag: String) = PeerSession(WebRtcRuntime.factory(appContext), emptyList(), tag)

    private companion object {
        const val STREAM_ID = "loopback"
        const val ECHO_TRACK_ID = "loopback-audio"
    }
}
