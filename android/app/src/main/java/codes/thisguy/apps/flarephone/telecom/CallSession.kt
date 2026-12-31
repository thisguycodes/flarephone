package codes.thisguy.apps.flarephone.telecom

import android.telecom.DisconnectCause
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.CallState
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.HangupReason
import codes.thisguy.apps.flarephone.backend.HangupRequest
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.SdpAnswer
import codes.thisguy.apps.flarephone.backend.SdpOffer
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.media.MediaEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app-to-Telecom half of one call (CallControl in production, which tests cannot create). The
 * requests return false when Telecom refuses or no longer has the call.
 */
interface TelecomCallHandle {
    /** Names the call in the system call log, whose "call back" sends it to the app. */
    val telecomId: String
    suspend fun answer(): Boolean
    suspend fun setActive(): Boolean
    suspend fun setInactive(): Boolean

    /** Telecom takes only the causes LOCAL, REMOTE, REJECTED and MISSED of [DisconnectCause]. */
    suspend fun disconnect(cause: Int): Boolean
    suspend fun requestRoute(routeId: String): Boolean
    suspend fun setMuted(muted: Boolean): Boolean
}

/**
 * State machine of one call, bridging Telecom, the backend and the media engine. The phase of
 * [initial] says which kind it is: RINGING (inbound) or DIALING (outbound).
 *
 * Not thread-safe: [scope] must be confined to one thread (Main.immediate in production, a test
 * dispatcher in tests) and every public function must be called on it. No function throws, and
 * the `onTelecom*` callbacks return without suspending so they always meet Telecom's 5 s limit.
 */
class CallSession(
    initial: CallUiState,
    private val backend: BackendApi,
    private val createMedia: () -> MediaEngine,
    private val host: CallHost,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<CallUiState> = _state.asStateFlow()

    val startedAt: Long = clock()
    var endedAt: Long? = null
        private set

    private val phase get() = _state.value.phase
    private val callId = initial.callId
    private val outbound = initial.direction == CallDirection.OUTBOUND

    /** Everything that must stop when the call ends; see [end]. */
    private val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    /** Null until Telecom has accepted the call, and again once Telecom itself has ended it. */
    private val telecom = MutableStateFlow<TelecomCallHandle?>(null)
    var telecomId: String? = null
        private set

    /** The user answered an inbound call on this device. */
    var answered = false
        private set

    /** Telecom answered the call itself, for another of its surfaces. */
    private var telecomAnswered = false

    private var media: MediaEngine? = null

    /** Our answer to the backend's media offer, once given. */
    private var mediaAnswer: SdpAnswer? = null

    private var streamLossJob: Job? = null

    private val dtmfMutex = Mutex()

    // ---- Lifecycle ----------------------------------------------------------------------------

    /** An inbound call rings from here on. An outgoing call starts once Telecom accepts it. */
    fun start() {
        if (outbound) return
        // delay() runs on the monotonic clock: the device's wall clock plays no part.
        jobs.launch {
            delay(RING_LIMIT_MS)
            if (phase == CallPhase.RINGING) end(CallEndReason.TIMEOUT, tellBackend = false)
        }
        // While the phone rings, only the stream reports a cancel or an answer elsewhere.
        listen()
    }

    private fun place() {
        jobs.launch {
            guarded {
                if (!enterMicrophone()) return@guarded fail()
                val engine = startMedia()
                val request = PlaceCallRequest(_state.value.lineId, _state.value.remoteNumber, engine.createPublishOffer())
                val answer = try {
                    retrying(PLACE_ATTEMPTS) { backend.placeCall(callId, request) }
                } catch (e: BackendException) {
                    // After any other failure the call may exist: failing hangs it up.
                    if (e.code != BackendException.LINE_BUSY) throw e
                    return@guarded end(CallEndReason.BUSY, tellBackend = false)
                }
                listen()
                engine.setPublishAnswer(answer.sdpAnswer)
            }
        }
    }

    // ---- Telecom wiring -------------------------------------------------------------------------

    /** Telecom has accepted the call. An outgoing call is placed from here on. */
    fun attachTelecom(handle: TelecomCallHandle) {
        telecomId = handle.telecomId
        telecom.value = handle
        scope.launch {
            state.first { it.phase == CallPhase.ENDED }
            if (telecom.value != null) handle.disconnect(disconnectCause())
        }
        if (outbound && phase != CallPhase.ENDED) place()
    }

    private fun disconnectCause(): Int = when (_state.value.endReason) {
        CallEndReason.LOCAL_HANGUP, CallEndReason.FAILED -> DisconnectCause.LOCAL
        CallEndReason.DECLINED -> if (outbound) DisconnectCause.REMOTE else DisconnectCause.REJECTED
        CallEndReason.CALLER_CANCELLED, CallEndReason.TIMEOUT ->
            if (outbound || answered) DisconnectCause.REMOTE else DisconnectCause.MISSED
        else -> DisconnectCause.REMOTE
    }

    /** Telecom (watch, car, headset) answers the call; Telecom itself is already answering. */
    fun onTelecomAnswer() {
        telecomAnswered = true
        if (phase != CallPhase.RINGING) return
        host.showCallScreen()
        connect()
    }

    /** Telecom disconnects the call on behalf of another surface. */
    fun onTelecomDisconnect() {
        telecom.value = null
        hangup()
    }

    /**
     * Telecom treats a normal return as "held": the microphone and remote audio must be off
     * from here on, also when the call is not active yet.
     */
    fun onTelecomHeld(held: Boolean) {
        if (phase != CallPhase.RINGING) applyHold(held)
    }

    fun onTelecomMuted(muted: Boolean) = applyMuted(muted)

    fun onRoutesChanged(available: List<AudioRoute>) = _state.update { it.copy(availableRoutes = available) }

    fun onCurrentRouteChanged(route: AudioRoute) = _state.update { it.copy(currentRoute = route) }

    // ---- User actions ---------------------------------------------------------------------------

    /** The user answers in the app. False if the call is not ringing (any more). */
    fun answer(): Boolean {
        if (phase != CallPhase.RINGING) return false
        connect()
        return true
    }

    /** While the call rings this declines it. */
    fun hangup() = end(
        if (phase == CallPhase.RINGING) CallEndReason.DECLINED else CallEndReason.LOCAL_HANGUP,
        tellBackend = true,
    )

    /** In-app mute. Telecom has to know, so that the car, the watch and the headset show the same state. */
    fun setMuted(muted: Boolean) {
        val handle = telecom.value ?: return
        applyMuted(muted)
        jobs.launch { handle.setMuted(muted) }
    }

    fun setHeld(held: Boolean) {
        val handle = telecom.value ?: return
        if (phase != CallPhase.ACTIVE || held == _state.value.held) return
        if (held) applyHold(true)
        jobs.launch {
            // Telecom may refuse to resume while another app's call is active; stay held then.
            if (held) handle.setInactive() else if (handle.setActive()) applyHold(false)
        }
    }

    fun selectRoute(routeId: String) {
        val handle = telecom.value ?: return
        jobs.launch { handle.requestRoute(routeId) }
    }

    fun sendDtmf(digits: String) {
        val valid = digits.filter { it in DTMF_CHARS }
        if (valid.isEmpty() || !takesDigits()) return
        jobs.launch {
            // The mutex is fair, so digits arrive in the order they were pressed.
            dtmfMutex.withLock {
                if (!takesDigits()) return@withLock
                try {
                    backend.sendDtmf(callId, DtmfRequest(valid))
                } catch (e: BackendException) {
                    // A lost digit does not end the call.
                    if (e.isNotSupported()) _state.update { it.copy(dtmfSupported = false) }
                }
            }
        }
    }

    private fun takesDigits() = _state.value.run { phase == CallPhase.ACTIVE && !held && dtmfSupported }

    // ---- Connecting -----------------------------------------------------------------------------

    /** The one way to the microphone, for every call: nothing is offered to the backend before it. */
    private suspend fun enterMicrophone(): Boolean =
        withTimeoutOrNull(MICROPHONE_LIMIT_MS) { host.enterMicrophone() } == true

    /** Another Telecom surface may have answered already, or may do so during the request. */
    private suspend fun answerOnTelecom(handle: TelecomCallHandle): Boolean =
        telecomAnswered || handle.answer() || telecomAnswered

    /** The phase changes at once, so the ringing stops with the answer. */
    private fun connect() {
        answered = true
        _state.update { it.copy(phase = CallPhase.CONNECTING) }
        jobs.launch {
            guarded {
                val handle = telecom.filterNotNull().first()
                if (!enterMicrophone() || !answerOnTelecom(handle)) return@guarded fail()
                val engine = startMedia()
                val offer = SdpOffer(engine.createPublishOffer())
                val answer = retrying(ATTEMPTS) { backend.answerCall(callId, offer) }
                engine.setPublishAnswer(answer.sdpAnswer)
            }
        }
    }

    /**
     * WebRTC moves the call to another network by itself. The call only fails when media stays
     * unconnected for [MEDIA_LOSS_LIMIT_MS], be it at setup or later.
     */
    private fun startMedia(): MediaEngine {
        val engine = createMedia()
        media = engine
        applyMediaFlags()
        jobs.launch {
            engine.connected.collectLatest { connected ->
                if (!connected) {
                    delay(MEDIA_LOSS_LIMIT_MS)
                    fail()
                }
            }
        }
        return engine
    }

    private fun applyMediaFlags() {
        val call = _state.value
        media?.setMicrophoneEnabled(!call.held && !call.muted)
        media?.setRemoteAudioEnabled(!call.held)
    }

    // ---- Event stream ---------------------------------------------------------------------------

    private fun listen() {
        jobs.launch {
            var backoff = EVENT_BACKOFF_MIN_MS
            while (true) {
                try {
                    backend.callEvents(callId).collect { event ->
                        streamLossJob?.cancel()
                        streamLossJob = null
                        backoff = EVENT_BACKOFF_MIN_MS
                        onEvent(event)
                    }
                } catch (e: BackendException) {
                    // Stream broke: the first event of the next one is the current state.
                }
                onStreamLost()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(EVENT_BACKOFF_MAX_MS)
            }
        }
    }

    private fun onStreamLost() {
        if (streamLossJob != null) return
        streamLossJob = jobs.launch {
            // Ringing does not need the backend: the push started it and the ring limit ends it.
            state.first { it.phase != CallPhase.RINGING }
            delay(STREAM_LOSS_LIMIT_MS)
            fail()
        }
    }

    private suspend fun onEvent(event: CallEvent) {
        when (event) {
            is CallEvent.State -> when (event.state) {
                CallState.CONNECTED -> markActive()
                CallState.ENDED -> end(event.endReason ?: CallEndReason.UNKNOWN, tellBackend = false)
                else -> Unit
            }
            is CallEvent.MediaOffer -> guarded {
                // An offer comes again after a reconnect if the backend has not seen its answer.
                val answer = mediaAnswer
                    ?: SdpAnswer(checkNotNull(media).acceptRemoteOffer(event.sdpOffer)).also { mediaAnswer = it }
                retrying(ATTEMPTS) { backend.answerMedia(callId, answer) }
            }
        }
    }

    private fun markActive() {
        if (phase != CallPhase.DIALING && phase != CallPhase.CONNECTING) return
        _state.update { it.copy(phase = CallPhase.ACTIVE, connectedAt = clock()) }
        // An inbound call is active for Telecom since it was answered, and a held one must not become it.
        if (!outbound || _state.value.held) return
        val handle = checkNotNull(telecom.value)
        jobs.launch { if (!handle.setActive()) fail() }
    }

    // ---- Hold / mute ----------------------------------------------------------------------------

    private fun applyMuted(muted: Boolean) {
        _state.update { it.copy(muted = muted) }
        applyMediaFlags()
    }

    private fun applyHold(held: Boolean) {
        _state.update { it.copy(held = held) }
        applyMediaFlags()
    }

    // ---- Ending ---------------------------------------------------------------------------------

    /** Also for a call that Android or Telecom does not take, or that loses its service. */
    fun fail() = end(CallEndReason.FAILED, tellBackend = true)

    /**
     * [tellBackend] whenever the end comes from this device, whatever was reached before it: the
     * caller must not keep hearing ringback for a call nobody will pick up.
     */
    private fun end(reason: CallEndReason, tellBackend: Boolean) {
        if (phase == CallPhase.ENDED) return
        endedAt = clock()
        _state.update { it.copy(phase = CallPhase.ENDED, endReason = reason) }
        // One of these may be the caller's own job; nothing below suspends in it.
        jobs.cancel()
        media?.close()
        media = null
        if (tellBackend) scope.launch { hangUpAtBackend(reason) }
    }

    private suspend fun hangUpAtBackend(reason: CallEndReason) {
        val request = HangupRequest(
            when (reason) {
                CallEndReason.DECLINED -> HangupReason.DECLINED
                CallEndReason.FAILED -> HangupReason.FAILED
                else -> null
            },
        )
        withTimeoutOrNull(HANGUP_LIMIT_MS) {
            try {
                backend.hangupCall(callId, request)
            } catch (e: BackendException) {
                // Best effort: the backend ends a call whose app is gone (callEvents in docs/backend-api.yaml).
            }
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    /** Repeats [request], which must be safe to repeat, after a temporary failure: up to [attempts] times in all. */
    private suspend fun <T> retrying(attempts: Int, request: suspend () -> T): T {
        repeat(attempts - 1) {
            try {
                return request()
            } catch (e: BackendException) {
                if (!e.isTransient) throw e
            }
            delay(RETRY_MS)
        }
        return request()
    }

    /** Runs [block]; any failure other than cancellation ends the call instead of escaping. */
    private suspend inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A call that is gone may live on another device, where a hangup would end it too.
            val gone = (e as? BackendException)?.code == BackendException.CALL_GONE
            if (gone) end(CallEndReason.UNKNOWN, tellBackend = false) else fail()
        }
    }

    companion object {
        /** The backend's answer window (docs/backend-api.yaml), counted from the arrival of the push. */
        const val RING_LIMIT_MS = 30_000L
        const val EVENT_BACKOFF_MIN_MS = 500L
        const val EVENT_BACKOFF_MAX_MS = 4_000L
        const val STREAM_LOSS_LIMIT_MS = 15_000L
        const val PLACE_ATTEMPTS = 3
        const val ATTEMPTS = 2
        const val RETRY_MS = 500L
        const val HANGUP_LIMIT_MS = 10_000L
        const val MEDIA_LOSS_LIMIT_MS = 20_000L

        /** From the answer (or from Telecom accepting an outgoing call) to the microphone. */
        const val MICROPHONE_LIMIT_MS = 5_000L
        private const val DTMF_CHARS = "0123456789*#"
    }
}

internal fun BackendException.isNotSupported() = httpStatus == 501 || code == BackendException.NOT_SUPPORTED
