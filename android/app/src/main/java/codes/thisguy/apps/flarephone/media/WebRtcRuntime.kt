package codes.thisguy.apps.flarephone.media

import android.annotation.SuppressLint
import android.content.Context
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Process-wide WebRTC state: one [PeerConnectionFactory] (it owns the native threads and the single
 * audio device module) and the one thread on which every PeerConnection call in this app is made.
 */
internal object WebRtcRuntime {
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sfu-webrtc").apply { isDaemon = true }
    }
    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()

    @Volatile
    private var factory: PeerConnectionFactory? = null

    @SuppressLint("StaticFieldLeak") // Holds the application context.
    @Volatile
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    fun factory(context: Context): PeerConnectionFactory =
        factory ?: synchronized(this) {
            factory ?: createFactory(context.applicationContext).also { factory = it }
        }

    private fun createFactory(appContext: Context): PeerConnectionFactory {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions(),
        )
        // Telecom owns the audio mode and routing; nothing in this package or the module touches them.
        val module = JavaAudioDeviceModule.builder(appContext).createAudioDeviceModule()
        audioDeviceModule = module
        try {
            // Audio only: the default (built-in) audio codec factories cover Opus and G.711.
            return PeerConnectionFactory.builder()
                .setAudioDeviceModule(module)
                .createPeerConnectionFactory()
        } finally {
            // The factory holds its own native reference.
            module.release()
        }
    }

    /**
     * Mutes in the recorder, which keeps running, so silence keeps being sent. A disabled track would
     * stop the recorder, and the SFU drops a track that sends nothing for 30 s.
     */
    fun setMicrophoneMuted(muted: Boolean) {
        audioDeviceModule?.setMicrophoneMute(muted)
    }
}

internal class MediaClosedException(what: String) : IllegalStateException("$what is closed")

/**
 * Runs suspending negotiation steps one at a time on the WebRTC thread and makes teardown safe
 * against them: [close] cancels whatever is in flight and queues the dispose block behind it, so
 * disposal never overlaps an operation and no operation starts afterwards.
 */
internal class SerialOps(private val what: String) {
    private val scope = CoroutineScope(SupervisorJob() + WebRtcRuntime.dispatcher)
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean get() = closed.get()

    suspend fun <T> run(block: suspend () -> T): T {
        if (isClosed) throw MediaClosedException(what)
        val deferred = scope.async { mutex.withLock { block() } }
        try {
            return deferred.await()
        } catch (e: CancellationException) {
            deferred.cancel()
            currentCoroutineContext().ensureActive()
            // The caller is still alive, so it was close() that cancelled the operation.
            throw MediaClosedException(what)
        }
    }

    /** Fire-and-forget work on the WebRTC thread; dropped once closed. */
    fun post(block: () -> Unit) {
        if (isClosed) return
        WebRtcRuntime.executor.execute { if (!isClosed) block() }
    }

    /** Returns false if already closed. [dispose] runs exactly once, on the WebRTC thread. */
    fun close(dispose: () -> Unit): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        scope.cancel()
        WebRtcRuntime.executor.execute(dispose)
        return true
    }
}
