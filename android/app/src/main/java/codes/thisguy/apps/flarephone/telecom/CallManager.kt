package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.HangupReason
import codes.thisguy.apps.flarephone.backend.HangupRequest
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.media.MediaEngine
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Creates the [CallSession] for a push or a dialled number, at most one at a time, refuses calls it
 * cannot take, writes finished calls to the call log and raises missed-call notifications. What
 * happens within a call is up to its session.
 *
 * Same threading rule as [CallSession]: [scope] is confined to one thread (the main thread) and all
 * functions are called on it.
 */
class CallManager(
    private val scope: CoroutineScope,
    private val backend: BackendApi,
    private val createMedia: () -> MediaEngine,
    private val calls: CallDao,
    private val notifications: AppNotifications,
    private val host: CallHost,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _current = MutableStateFlow<CallSession?>(null)

    /** The latest call. It stays here after its end, so that a repeated push for it is recognised. */
    val current: StateFlow<CallSession?> = _current.asStateFlow()

    /** The state of [current]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val call: Flow<CallUiState?> = current.flatMapLatest { it?.state ?: flowOf(null) }

    /** The call that has not ended yet, if any. */
    val active: CallSession?
        get() = current.value?.takeIf { it.state.value.phase != CallPhase.ENDED }

    /** Does nothing while another call exists or [CallingSetup] is not ready. */
    fun placeCall(lineId: String, number: String, displayName: String?) {
        if (active != null || !host.isReady()) return
        start(CallUiState(newId(), CallDirection.OUTBOUND, lineId, number, displayName, CallPhase.DIALING))
    }

    fun onIncomingCallPush(push: PushPayload.IncomingCall, displayName: String?) {
        // FCM may redeliver; a push for the current (even just-ended) call is not a new call.
        if (current.value?.state?.value?.callId == push.callId) return
        when {
            active != null -> refuse(push, displayName, HangupReason.BUSY, CallEndReason.BUSY)
            !host.isReady() -> refuse(push, displayName, HangupReason.FAILED, CallEndReason.FAILED)
            else -> start(
                CallUiState(push.callId, CallDirection.INBOUND, push.lineId, push.from, displayName, CallPhase.RINGING),
            )
        }
    }

    /** False, without any effect, unless [callId] is the call that is ringing: an answer can be stale. */
    fun answer(callId: String): Boolean = active?.takeIf { it.state.value.callId == callId }?.answer() == true

    private fun start(initial: CallUiState) {
        val session = CallSession(initial, backend, createMedia, host, scope, clock)
        _current.value = session
        scope.launch { onEnded(session, session.state.first { it.phase == CallPhase.ENDED }) }
        session.start()
        // Without the service there is no Telecom call: the call fails.
        if (!host.startCallService()) session.fail()
    }

    private suspend fun onEnded(session: CallSession, state: CallUiState) {
        val record = CallRecord(
            callId = state.callId,
            telecomId = session.telecomId,
            lineId = state.lineId,
            direction = state.direction,
            remoteNumber = state.remoteNumber,
            startedAt = session.startedAt,
            answeredAt = state.connectedAt,
            endedAt = session.endedAt,
            endReason = state.endReason,
        )
        // One that the change feed has already brought was announced from there.
        val news = store(record)
        // A call the user answered here and that then failed was seen, not missed.
        if (news && record.missed && !session.answered) notifications.showMissedCall(record, state.displayName)
    }

    /** An incoming call that does not even get to ring: rejected and announced as missed. */
    private fun refuse(push: PushPayload.IncomingCall, displayName: String?, reason: HangupReason, endReason: CallEndReason) {
        val now = clock()
        val record = CallRecord(
            callId = push.callId,
            telecomId = null,
            lineId = push.lineId,
            direction = CallDirection.INBOUND,
            remoteNumber = push.from,
            startedAt = now,
            answeredAt = null,
            endedAt = now,
            endReason = endReason,
        )
        notifications.showMissedCall(record, displayName)
        scope.launch { store(record) }
        scope.launch {
            try {
                backend.hangupCall(push.callId, HangupRequest(reason))
            } catch (e: BackendException) {
                // The call rings out on the backend's own timer.
            }
        }
    }

    /** See [CallDao.addEnded]. */
    private suspend fun store(record: CallRecord): Boolean =
        try {
            calls.addEnded(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed local write must not take the call flow down; the change feed repairs it.
            true
        }
}
