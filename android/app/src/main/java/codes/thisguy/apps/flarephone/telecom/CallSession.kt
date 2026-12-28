package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.CallState
import codes.thisguy.apps.flarephone.backend.DeclineReason
import codes.thisguy.apps.flarephone.backend.DeclineRequest
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.IceServer
import codes.thisguy.apps.flarephone.backend.MediaOfferRequest
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.RenegotiateRequest
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.media.MediaConnectionState
import codes.thisguy.apps.flarephone.media.MediaEngine
import codes.thisguy.apps.flarephone.media.MediaEngineFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The disconnect causes androidx.core.telecom accepts from the app. */
enum class TelecomDisconnect { LOCAL, REMOTE, REJECTED, MISSED }

/**
 * The app-to-Telecom half of one call (CallControlScope in production). The requests return
 * false instead of throwing when Telecom refuses or the call is no longer tracked.
 */
interface TelecomCallHandle {
    /** UUID string of CallControlScope.getCallId(). */
    val telecomId: String
    suspend fun answer(): Boolean
    suspend fun setActive(): Boolean
    suspend fun setInactive(): Boolean
    suspend fun disconnect(cause: TelecomDisconnect): Boolean
    suspend fun requestRoute(routeId: String): Boolean

    /**
     * Sets the system microphone mute, which is the mute Telecom tracks and reports back through
     * its `isMuted` flow.
     */
    fun setMicrophoneMuted(muted: Boolean)
}

/** The call screen, and the microphone that Android only hands out while it is on screen. */
interface CallScreenHost {
    /**
     * Opens the call screen for an answer from another Telecom surface. Android only allows this
     * from the background while Telecom's onAnswer runs, so it is called right there.
     */
    fun showCallScreen()

    /**
     * Suspends until the call screen is resumed, then puts the call service into the microphone
     * foreground state. False if Android refuses.
     */
    suspend fun enterMicrophone(): Boolean
}

/**
 * State machine of one call, bridging Telecom, the backend and the media engine.
 *
 * Not thread-safe: [scope] must be confined to one thread (Main.immediate in production, a test
 * dispatcher in tests) and every public function must be called on it. No function throws, and
 * the `onTelecom*` callbacks return without suspending so they always meet Telecom's 5 s limit.
 */
class CallSession private constructor(
    initial: CallUiState,
    /** How long an inbound call may still ring, counted from [start] on the monotonic clock. */
    private val ringTimeoutMs: Long?,
    private val backend: BackendApi,
    private val mediaFactory: MediaEngineFactory,
    private val screen: CallScreenHost,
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
    private val outbound get() = _state.value.direction == CallDirection.OUTBOUND

    /** Null until Telecom has accepted the call. */
    private val telecom = MutableStateFlow<TelecomCallHandle?>(null)
    val telecomId: String? get() = telecom.value?.telecomId

    private var pendingDisconnect: TelecomDisconnect? = null

    /** The user answered an inbound call on this device. */
    var answered = false
        private set

    /** Telecom answered the call itself, for another of its surfaces. */
    private var telecomAnswered = false

    private var media: MediaEngine? = null
    private var iceServers: Deferred<Result<List<IceServer>>>? = null

    /** The answers given so far, by session. */
    private val answers = mutableMapOf<String, String>()

    /** Telecom asked for hold before the call was active; honoured when it becomes active. */
    private var pendingHold = false

    private var expiryJob: Job? = null
    private var connectJob: Job? = null
    private var eventsJob: Job? = null
    private var mediaWatchJob: Job? = null
    private var streamLossJob: Job? = null
    private var mediaLossJob: Job? = null
    private var endActionJob: Job? = null

    private val dtmfMutex = Mutex()

    // ---- Lifecycle ----------------------------------------------------------------------------

    /** Starts the ring timeout of an inbound call. An outgoing call starts once Telecom accepts it. */
    fun start() {
        if (outbound) return
        // delay() runs on the monotonic clock: the device's wall clock plays no part in expiry.
        expiryJob = scope.launch {
            delay(checkNotNull(ringTimeoutMs))
            if (phase == CallPhase.RINGING) end(CallEndReason.TIMEOUT, TelecomDisconnect.MISSED, EndAction.NONE)
        }
        requestIceServers()
        // While the phone rings, only the stream reports a cancel or an answer elsewhere.
        startEvents()
    }

    private fun startOutgoing() {
        requestIceServers()
        connectJob = scope.launch {
            guarded {
                if (!enterMicrophone()) return@guarded fail()
                val request = PlaceCallRequest(_state.value.lineId, _state.value.remoteNumber)
                val info = try {
                    retrying(PLACE_ATTEMPTS) { backend.placeCall(callId, request) }
                } catch (e: BackendException) {
                    // After any other failure the call may exist: failing hangs it up.
                    if (e.code != BackendException.LINE_BUSY) throw e
                    return@guarded end(CallEndReason.BUSY, TelecomDisconnect.REMOTE, EndAction.NONE)
                }
                startEvents()
                applyRemoteState(info.state, info.endReason)
                publishMedia()
            }
        }
    }

    // ---- Telecom wiring -------------------------------------------------------------------------

    /** Telecom has accepted the call (the addCall block runs). An outgoing call is placed from here on. */
    fun attachTelecom(handle: TelecomCallHandle) {
        telecom.value = handle
        if (phase == CallPhase.ENDED) {
            pendingDisconnect?.let { disconnectTelecom(handle, it) }
        } else if (outbound) {
            startOutgoing()
        }
    }

    private fun disconnectTelecom(handle: TelecomCallHandle, cause: TelecomDisconnect) {
        scope.launch { handle.disconnect(cause) }
    }

    /** Telecom (watch, car, headset) answers the call; Telecom itself is already answering. */
    fun onTelecomAnswer() {
        telecomAnswered = true
        if (phase != CallPhase.RINGING) return
        screen.showCallScreen()
        beginConnecting()
    }

    /** Telecom disconnects the call on behalf of another surface. */
    fun onTelecomDisconnect() {
        when (phase) {
            CallPhase.ENDED -> Unit
            CallPhase.RINGING -> end(CallEndReason.DECLINED, null, EndAction.DECLINE)
            else -> end(CallEndReason.LOCAL_HANGUP, null, EndAction.HANGUP)
        }
    }

    /**
     * Telecom treats a normal return as "held": the microphone and remote audio must be off
     * from here on, also when the call is not active yet.
     */
    fun onTelecomSetInactive() {
        when (phase) {
            CallPhase.ACTIVE -> applyHold(true)
            CallPhase.DIALING, CallPhase.CONNECTING -> {
                pendingHold = true
                applyMediaFlags()
            }
            else -> Unit
        }
    }

    fun onTelecomSetActive() {
        when (phase) {
            CallPhase.HELD -> applyHold(false)
            CallPhase.DIALING, CallPhase.CONNECTING -> {
                pendingHold = false
                applyMediaFlags()
            }
            else -> Unit
        }
    }

    /** The call could not be hosted, or Telecom no longer tracks it: a live call fails. */
    fun onTelecomClosed() {
        pendingDisconnect = null
        end(CallEndReason.FAILED, null, failureAction())
    }

    fun onTelecomMuted(muted: Boolean) = applyMuted(muted)

    fun onRoutesChanged(available: List<AudioRoute>) = _state.update { it.copy(availableRoutes = available) }

    fun onCurrentRouteChanged(route: AudioRoute?) = _state.update { it.copy(currentRoute = route) }

    // ---- User actions ---------------------------------------------------------------------------

    /** The user answers in the app. False if the call is not ringing (any more). */
    fun answer(): Boolean {
        if (phase != CallPhase.RINGING) return false
        beginConnecting()
        return true
    }

    fun decline() {
        if (phase == CallPhase.RINGING) {
            end(CallEndReason.DECLINED, TelecomDisconnect.REJECTED, EndAction.DECLINE)
        }
    }

    fun hangup() {
        when (phase) {
            CallPhase.ENDED -> Unit
            CallPhase.RINGING -> decline()
            else -> end(CallEndReason.LOCAL_HANGUP, TelecomDisconnect.LOCAL, EndAction.HANGUP)
        }
    }

    /** Returns once the backend has been told that the call ended, or that has been given up. */
    suspend fun awaitEndAction() {
        endActionJob?.join()
    }

    /**
     * In-app mute. Telecom's mute is the system microphone mute, so the two are kept as one
     * state: the request also goes to the system, otherwise an in-app unmute could not undo a
     * mute made on a Telecom surface (car, watch, headset) and the UI would claim a live mic.
     */
    fun setMuted(muted: Boolean) {
        val handle = telecom.value ?: return
        if (phase == CallPhase.ENDED) return
        applyMuted(muted)
        handle.setMicrophoneMuted(muted)
    }

    fun setHeld(held: Boolean) {
        val handle = telecom.value ?: return
        if (held && phase == CallPhase.ACTIVE) {
            applyHold(true)
            scope.launch { guarded { handle.setInactive() } }
        } else if (!held && phase == CallPhase.HELD) {
            scope.launch {
                guarded {
                    // Telecom may refuse while another app's call is active; stay held then.
                    if (handle.setActive() && phase == CallPhase.HELD) applyHold(false)
                }
            }
        }
    }

    fun selectRoute(routeId: String) {
        val handle = telecom.value ?: return
        if (phase == CallPhase.ENDED) return
        scope.launch { guarded { handle.requestRoute(routeId) } }
    }

    fun sendDtmf(digits: String) {
        val valid = digits.filter { it in DTMF_CHARS }
        if (valid.isEmpty() || phase != CallPhase.ACTIVE || !_state.value.dtmfSupported) return
        scope.launch {
            guarded {
                // The mutex is fair, so digits arrive in the order they were pressed.
                dtmfMutex.withLock {
                    if (phase != CallPhase.ACTIVE || !_state.value.dtmfSupported) return@withLock
                    try {
                        backend.sendDtmf(callId, DtmfRequest(valid))
                    } catch (e: BackendException) {
                        // A lost digit does not end the call.
                        if (e.isNotSupported()) _state.update { it.copy(dtmfSupported = false) }
                    }
                }
            }
        }
    }

    // ---- Connecting -----------------------------------------------------------------------------

    /** The one way to the microphone, for every call: nothing is published or answered before it. */
    private suspend fun enterMicrophone(): Boolean =
        withTimeoutOrNull(MICROPHONE_LIMIT_MS) { screen.enterMicrophone() } == true

    /** Another Telecom surface may have answered already, or may do so during the request. */
    private suspend fun answerOnTelecom(handle: TelecomCallHandle): Boolean =
        telecomAnswered || handle.answer() || telecomAnswered

    /** The phase changes at once, so the ringing stops with the answer. */
    private fun beginConnecting() {
        expiryJob?.cancel()
        answered = true
        _state.update { it.copy(phase = CallPhase.CONNECTING) }
        connectJob = scope.launch {
            guarded {
                val handle = telecom.filterNotNull().first()
                if (!enterMicrophone() || !answerOnTelecom(handle)) return@guarded fail()
                publishMedia()
                val info = retrying(ATTEMPTS) { backend.answerCall(callId) }
                applyRemoteState(info.state, info.endReason)
            }
        }
    }

    private suspend fun publishMedia() {
        val ice = iceServers()
        val engine = ensureMedia()
        val offer = engine.createPublishOffer(MediaEngine.PUBLISH_SESSION, ice)
        val answer = backend.offerMedia(callId, MediaOfferRequest(MediaEngine.PUBLISH_SESSION, offer))
        engine.setPublishAnswer(MediaEngine.PUBLISH_SESSION, answer.sdpAnswer)
    }

    /** Asked for when the call starts, so that connecting does not wait for them. */
    private fun requestIceServers() {
        iceServers = scope.async { runCatching { backend.getIceServers().iceServers } }
    }

    private suspend fun iceServers(): List<IceServer> {
        val servers = checkNotNull(iceServers).await().getOrElse { backend.getIceServers().iceServers }
        // The call may have ended meanwhile; no media engine may be created after that.
        currentCoroutineContext().ensureActive()
        return servers
    }

    private fun ensureMedia(): MediaEngine = media ?: mediaFactory.create().also { engine ->
        media = engine
        applyMediaFlags()
        mediaWatchJob = scope.launch {
            guarded {
                engine.state.collect(::onMediaState)
            }
        }
    }

    /**
     * WebRTC moves the call to another network by itself. The call only fails when media stays
     * unconnected for [MEDIA_LOSS_LIMIT_MS], be it at setup or later.
     */
    private fun onMediaState(state: MediaConnectionState) {
        if (state == MediaConnectionState.CONNECTED) {
            mediaLossJob?.cancel()
            mediaLossJob = null
        } else if (state != MediaConnectionState.NEW && mediaLossJob == null) {
            mediaLossJob = scope.launch {
                delay(MEDIA_LOSS_LIMIT_MS)
                fail()
            }
        }
    }

    private fun applyMediaFlags() {
        val held = phase == CallPhase.HELD || pendingHold
        media?.setMicrophoneEnabled(!held && !_state.value.muted)
        media?.setRemoteAudioEnabled(!held)
    }

    // ---- Event stream ---------------------------------------------------------------------------

    private fun startEvents() {
        eventsJob = scope.launch {
            guarded {
                var backoff = EVENT_BACKOFF_MIN_MS
                while (true) {
                    try {
                        backend.callEvents(callId).collect { event ->
                            streamLossJob?.cancel()
                            streamLossJob = null
                            backoff = EVENT_BACKOFF_MIN_MS
                            onEvent(event)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Stream broke: the first event of the next one is the current state.
                    }
                    if (phase == CallPhase.ENDED) return@guarded
                    onStreamLost()
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(EVENT_BACKOFF_MAX_MS)
                }
            }
        }
    }

    private fun onStreamLost() {
        if (streamLossJob != null) return
        streamLossJob = scope.launch {
            // Ringing does not need the backend: the push started it and the ring timeout ends it.
            state.first { it.phase != CallPhase.RINGING }
            delay(STREAM_LOSS_LIMIT_MS)
            fail()
        }
    }

    private suspend fun onEvent(event: CallEvent) {
        when (event) {
            is CallEvent.State -> applyRemoteState(event.state, event.endReason)
            is CallEvent.MediaOffer -> guarded {
                // An offer comes again after a reconnect if the backend has not seen its answer.
                val answer = answers.getOrPut(event.session) { acceptOffer(event) }
                retrying(ATTEMPTS) { backend.renegotiateMedia(callId, RenegotiateRequest(event.session, answer)) }
            }
        }
    }

    private suspend fun acceptOffer(offer: CallEvent.MediaOffer): String {
        val ice = iceServers()
        return ensureMedia().acceptRemoteOffer(offer.session, offer.sdpOffer, ice)
    }

    private fun applyRemoteState(state: CallState, endReason: CallEndReason?) {
        when (state) {
            CallState.CONNECTED -> markActive()
            CallState.ENDED -> endRemote(endReason ?: CallEndReason.UNKNOWN)
            else -> Unit
        }
    }

    private fun markActive() {
        if (phase != CallPhase.DIALING && phase != CallPhase.CONNECTING) return
        // Telecom put the call on hold while it was being set up: it connects held, with the
        // microphone and remote audio off, and Telecom is not asked to make it active.
        val held = pendingHold
        pendingHold = false
        _state.update { it.copy(phase = if (held) CallPhase.HELD else CallPhase.ACTIVE, connectedAt = clock()) }
        applyMediaFlags()
        if (!held && outbound) {
            // An inbound call is active for Telecom since it was answered.
            val handle = checkNotNull(telecom.value)
            scope.launch { guarded { if (!handle.setActive()) fail() } }
        }
    }

    // ---- Hold / mute ----------------------------------------------------------------------------

    private fun applyMuted(muted: Boolean) {
        if (phase == CallPhase.ENDED || _state.value.muted == muted) return
        _state.update { it.copy(muted = muted) }
        applyMediaFlags()
    }

    private fun applyHold(held: Boolean) {
        _state.update { it.copy(phase = if (held) CallPhase.HELD else CallPhase.ACTIVE) }
        applyMediaFlags()
    }

    // ---- Ending ---------------------------------------------------------------------------------

    private enum class EndAction { NONE, DECLINE, HANGUP }

    /**
     * A failure must tell the backend whatever was reached before it. While ringing the call is
     * declined, like every call this device cannot take. Once answered, hangupCall rejects a call
     * that is still pending (so the caller does not keep hearing ringback for a call nobody will
     * pick up) and releases media that was already published.
     */
    private fun failureAction() = if (phase == CallPhase.RINGING) EndAction.DECLINE else EndAction.HANGUP

    private fun fail() = end(CallEndReason.FAILED, TelecomDisconnect.LOCAL, failureAction())

    /** The far end or the backend ended the call. */
    private fun endRemote(reason: CallEndReason) {
        val unanswered = !outbound && !answered
        val missed = reason == CallEndReason.CALLER_CANCELLED || reason == CallEndReason.TIMEOUT
        end(reason, if (unanswered && missed) TelecomDisconnect.MISSED else TelecomDisconnect.REMOTE, EndAction.NONE)
    }

    /**
     * The backend refused a request because the call is over or was answered on another device. It
     * is not hung up: that would end it on the other device too.
     */
    private suspend fun endGone() {
        val reason = try {
            val info = backend.getCall(callId)
            if (info.state == CallState.ENDED) info.endReason else CallEndReason.ANSWERED_ELSEWHERE
        } catch (e: BackendException) {
            null
        }
        val connected = _state.value.connectedAt != null
        endRemote(reason ?: if (connected) CallEndReason.UNKNOWN else CallEndReason.CALLER_CANCELLED)
    }

    /** [telecomCause] null means Telecom already knows (it initiated or dropped the call). */
    private fun end(reason: CallEndReason, telecomCause: TelecomDisconnect?, action: EndAction) {
        if (phase == CallPhase.ENDED) return
        endedAt = clock()
        _state.update { it.copy(phase = CallPhase.ENDED, endReason = reason) }
        // Any of these may be the caller's own job; nothing below suspends in it.
        listOf(expiryJob, connectJob, eventsJob, mediaWatchJob, streamLossJob, mediaLossJob, iceServers)
            .forEach { it?.cancel() }
        val handle = telecom.value
        // The system mute outlives the call unless it is cleared.
        if (_state.value.muted) handle?.setMicrophoneMuted(false)
        try {
            media?.close()
        } catch (e: Exception) {
            // Releasing native media must not keep the call from ending.
        }
        media = null
        if (telecomCause != null) {
            if (handle != null) disconnectTelecom(handle, telecomCause) else pendingDisconnect = telecomCause
        }
        if (action != EndAction.NONE) endActionJob = scope.launch { guarded { runEndAction(action) } }
    }

    private suspend fun runEndAction(action: EndAction) {
        withTimeoutOrNull(END_ACTION_TIMEOUT_MS) {
            try {
                when (action) {
                    EndAction.DECLINE -> backend.declineCall(
                        callId,
                        DeclineRequest(if (state.value.endReason == CallEndReason.DECLINED) DeclineReason.DECLINED else DeclineReason.FAILED),
                    )
                    EndAction.HANGUP -> backend.hangupCall(callId)
                    EndAction.NONE -> Unit
                }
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
            if ((e as? BackendException)?.code == BackendException.CALL_GONE) endGone() else fail()
        }
    }

    companion object {
        const val EVENT_BACKOFF_MIN_MS = 500L
        const val EVENT_BACKOFF_MAX_MS = 4_000L
        const val STREAM_LOSS_LIMIT_MS = 15_000L
        const val PLACE_ATTEMPTS = 3
        const val ATTEMPTS = 2
        const val RETRY_MS = 500L
        const val END_ACTION_TIMEOUT_MS = 10_000L
        const val MEDIA_LOSS_LIMIT_MS = 20_000L

        /** From the answer (or from Telecom accepting an outgoing call) to the microphone. */
        const val MICROPHONE_LIMIT_MS = 5_000L
        private const val DTMF_CHARS = "0123456789*#"

        /** [ringTimeoutMs] is how long the call may still ring from now; see `PushPayload.IncomingCall.ringTimeoutMs`. */
        fun incoming(
            callId: String,
            lineId: String,
            from: String,
            displayName: String?,
            ringTimeoutMs: Long,
            backend: BackendApi,
            mediaFactory: MediaEngineFactory,
            screen: CallScreenHost,
            scope: CoroutineScope,
            clock: () -> Long,
        ) = CallSession(
            CallUiState(callId, CallDirection.INBOUND, lineId, from, displayName, CallPhase.RINGING),
            ringTimeoutMs, backend, mediaFactory, screen, scope, clock,
        )

        /** [callId] is a new UUID; the backend creates the call under it. */
        fun outgoing(
            callId: String,
            lineId: String,
            to: String,
            displayName: String?,
            backend: BackendApi,
            mediaFactory: MediaEngineFactory,
            screen: CallScreenHost,
            scope: CoroutineScope,
            clock: () -> Long,
        ) = CallSession(
            CallUiState(callId, CallDirection.OUTBOUND, lineId, to, displayName, CallPhase.DIALING),
            null, backend, mediaFactory, screen, scope, clock,
        )
    }
}

internal fun BackendException.isNotSupported() = httpStatus == 501 || code == BackendException.NOT_SUPPORTED
