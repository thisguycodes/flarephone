package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.DeclineReason
import codes.thisguy.apps.flarephone.backend.DeclineRequest
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.media.MediaEngineFactory
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** The Android side the controller needs; implemented by [DefaultCallManager]. */
internal interface CallHost : CallScreenHost {
    /** Whether calling setup is complete; without it no call is placed or taken. */
    fun isReady(): Boolean

    /** Starts the foreground call service. False if the system refuses (background start). */
    fun startCallService(): Boolean
    fun playDtmfTone(digit: Char)
}

/**
 * Owns the single [CallSession]: creates it for pushes and dial requests, refuses calls it cannot
 * take, writes finished calls to the call log and raises missed-call notifications.
 *
 * Android-free. Same threading rule as [CallSession]: [scope] is confined to one thread and all
 * functions are called on it.
 */
internal class CallController(
    private val scope: CoroutineScope,
    private val backend: BackendApi,
    private val mediaEngineFactory: MediaEngineFactory,
    private val callLog: CallLogRepository,
    private val notifications: AppNotifications,
    private val host: CallHost,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _call = MutableStateFlow<CallUiState?>(null)
    val call: StateFlow<CallUiState?> = _call.asStateFlow()

    /** The latest call; it may have ended. */
    private var current: CallSession? = null
    private var lingerJob: Job? = null
    private var logJob: Job? = null

    /** The session that has not ended yet, if any. */
    val activeSession: CallSession?
        get() = current?.takeIf { it.state.value.phase != CallPhase.ENDED }

    fun placeCall(lineId: String, number: String, displayName: String?) {
        if (activeSession != null || lineId.isBlank() || number.isBlank() || !host.isReady()) return
        launchSession(
            CallSession.outgoing(
                newId(), lineId, number, displayName,
                backend, mediaEngineFactory, host, scope, clock,
            ),
        )
    }

    fun onIncomingCallPush(push: PushPayload.IncomingCall) {
        // FCM may redeliver; a push for the current (even just-ended) call is not a new call.
        if (current?.state?.value?.callId == push.callId) return
        when {
            activeSession != null -> refuse(push, DeclineReason.BUSY, CallEndReason.BUSY)
            !host.isReady() -> refuse(push, DeclineReason.FAILED, CallEndReason.FAILED)
            else -> launchSession(
                CallSession.incoming(
                    push.callId, push.lineId, push.from, push.displayName, push.ringTimeoutMs,
                    backend, mediaEngineFactory, host, scope, clock,
                ),
            )
        }
    }

    /** An incoming call that does not even get to ring: declined and announced as missed. */
    private fun refuse(push: PushPayload.IncomingCall, reason: DeclineReason, endReason: CallEndReason) {
        recordMissed(push, endReason)
        scope.launch {
            try {
                backend.declineCall(push.callId, DeclineRequest(reason))
            } catch (e: BackendException) {
                // The call rings out on the backend's own timer.
            }
        }
    }

    /** False, without any effect, unless [callId] is the call that is ringing: an answer can be stale. */
    fun answer(callId: String): Boolean =
        activeSession?.takeIf { it.state.value.callId == callId }?.answer() == true

    fun decline() = activeSession?.decline()
    fun hangup() = activeSession?.hangup()
    fun setMuted(muted: Boolean) = activeSession?.setMuted(muted)
    fun setHeld(held: Boolean) = activeSession?.setHeld(held)
    fun selectRoute(routeId: String) = activeSession?.selectRoute(routeId)

    fun sendDtmf(digits: String) {
        val session = activeSession ?: return
        if (session.state.value.phase != CallPhase.ACTIVE) return
        digits.lastOrNull()?.let(host::playDtmfTone)
        session.sendDtmf(digits)
    }

    /** Hangs up the current call, if any; returns once the backend has been told and the call is logged. */
    suspend fun endCall() {
        current?.run {
            hangup()
            awaitEndAction()
        }
        logJob?.join()
    }

    private fun launchSession(session: CallSession) {
        lingerJob?.cancel()
        current = session
        _call.value = session.state.value
        scope.launch {
            val ended = session.state.onEach { if (current === session) _call.value = it }
                .first { it.phase == CallPhase.ENDED }
            onSessionEnded(session, ended)
        }
        session.start()
        // Without the service there is no Telecom call: the call fails.
        if (!host.startCallService()) session.onTelecomClosed()
    }

    private fun onSessionEnded(session: CallSession, state: CallUiState) {
        val record = CallRecord(
            callId = state.callId,
            telecomId = session.telecomId,
            lineId = state.lineId,
            direction = state.direction,
            remoteNumber = state.remoteNumber,
            displayName = state.displayName,
            startedAt = session.startedAt,
            answeredAt = state.connectedAt,
            endedAt = session.endedAt,
            endReason = state.endReason,
        )
        logJob = scope.launch { upsertQuietly(record) }
        // A call the user answered here and that then failed was seen, not missed.
        if (record.missed && !session.answered) {
            notifications.showMissedCall(state.remoteNumber, state.displayName, state.callId)
        }
        if (current !== session) return
        lingerJob = scope.launch {
            delay(ENDED_LINGER_MS)
            if (current === session) {
                current = null
                _call.value = null
            }
        }
    }

    /** An inbound call that never rang on this device: call log entry plus notification. */
    private fun recordMissed(push: PushPayload.IncomingCall, reason: CallEndReason) {
        notifications.showMissedCall(push.from, push.displayName, push.callId)
        val now = clock()
        val record = CallRecord(
            callId = push.callId,
            telecomId = null,
            lineId = push.lineId,
            direction = CallDirection.INBOUND,
            remoteNumber = push.from,
            displayName = push.displayName,
            startedAt = now,
            answeredAt = null,
            endedAt = now,
            endReason = reason,
        )
        scope.launch { upsertQuietly(record) }
    }

    private suspend fun upsertQuietly(record: CallRecord) {
        try {
            callLog.upsert(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed local write must not take the call flow down; the change feed repairs it.
        }
    }

    companion object {
        const val ENDED_LINGER_MS = 2_000L
    }
}
