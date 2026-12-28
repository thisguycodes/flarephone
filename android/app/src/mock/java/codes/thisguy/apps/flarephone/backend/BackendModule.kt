package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.media.LoopbackRemotePeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** mock flavor: an in-process [FakeBackendApi] whose "SFU" is a loopback PeerConnection. */
object BackendModule {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, tokenStore: TokenStore): BackendApi {
        val appContext = context.applicationContext
        return FakeBackendApi(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            remotePeerFactory = { LoopbackPeerAdapter(LoopbackRemotePeer(appContext)) },
            timings = FakeTimings(latencyMs = 120),
        )
    }
}

private class LoopbackPeerAdapter(private val peer: LoopbackRemotePeer) : RemotePeer {
    override suspend fun answerPublishOffer(sdpOffer: String): String = peer.answerPublishOffer(sdpOffer)
    override suspend fun createSubscribeOffer(): String = peer.createSubscribeOffer()
    override suspend fun setSubscribeAnswer(sdpAnswer: String) = peer.setSubscribeAnswer(sdpAnswer)
    override fun close() = peer.close()
}
