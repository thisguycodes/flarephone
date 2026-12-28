package codes.thisguy.apps.flarephone.ui

import android.content.Intent
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

sealed interface MainEvent {
    data class OpenThread(val conversationId: String, val draft: String?) : MainEvent
    /** An emergency number: the phone's own dialer takes over. */
    data class OpenDialer(val intent: Intent) : MainEvent
    data class Notice(@StringRes val message: Int) : MainEvent
    /** A call exists (just placed, or already ongoing): bring up the call screen. */
    data object ShowCall : MainEvent
    /** Calls need something from the user first. */
    data object ShowSetup : MainEvent
}

enum class LineUse { VOICE, TEXT }

/** The selected line if it can do [use], otherwise the first line that can. */
fun SessionState.lineFor(use: LineUse): Line? {
    val loggedIn = this as? SessionState.LoggedIn ?: return null
    fun Line.capable() = when (use) {
        LineUse.VOICE -> capabilities.voice
        LineUse.TEXT -> capabilities.sms || capabilities.mms
    }
    val lines = loggedIn.account.lines
    return lines.firstOrNull { it.id == loggedIn.selectedLineId && it.capable() } ?: lines.firstOrNull { it.capable() }
}

/** Cross-screen actions: placing calls and opening message threads from anywhere. */
class MainViewModel(
    private val sessionRepository: SessionRepository,
    private val messages: MessageRepository,
    private val callManager: CallManager,
    private val callingSetup: CallingSetup,
    private val contactNames: ContactNames,
) : ViewModel() {
    val session: StateFlow<SessionState> = sessionRepository.state
    val activeCall: StateFlow<CallUiState?> = callManager.call

    private val _events = Channel<MainEvent>(Channel.BUFFERED)
    val events: Flow<MainEvent> = _events.receiveAsFlow()

    fun notify(@StringRes message: Int) {
        _events.trySend(MainEvent.Notice(message))
    }

    fun placeCall(number: String, displayName: String?) {
        if (callingSetup.isEmergencyNumber(number)) {
            val dialer = callingSetup.emergencyDialer(number) ?: return notify(R.string.error_emergency_number)
            _events.trySend(MainEvent.OpenDialer(dialer))
            return
        }
        val current = callManager.call.value
        if (current != null && current.phase != CallPhase.ENDED) {
            // One call at a time: surface the existing call instead of stacking a second one.
            _events.trySend(MainEvent.ShowCall)
            return
        }
        callingSetup.refresh()
        if (!callingSetup.status.value.ready) {
            _events.trySend(MainEvent.ShowSetup)
            return
        }
        val line = session.value.lineFor(LineUse.VOICE) ?: return notify(R.string.error_no_voice_line)
        val target = PhoneNumbers.dialable(number, line.countryIso) ?: return notify(R.string.error_invalid_number)
        viewModelScope.launch {
            callManager.placeCall(line.id, target, displayName?.takeIf { it.isNotBlank() } ?: contactNames.nameFor(target))
            _events.send(MainEvent.ShowCall)
        }
    }

    fun openThread(numbers: List<String>, draft: String? = null) {
        val line = session.value.lineFor(LineUse.TEXT) ?: return notify(R.string.error_no_text_line)
        val recipients = numbers.map { PhoneNumbers.dialable(it, line.countryIso) ?: return notify(R.string.error_invalid_number) }
        // The line itself is not a participant (docs/backend-api.md, conversation key).
        val participants = recipients.distinct() - line.number
        if (participants.isEmpty()) return notify(R.string.error_invalid_number)
        viewModelScope.launch {
            try {
                val id = messages.conversationFor(line.id, participants)
                _events.send(MainEvent.OpenThread(id, draft))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify(R.string.error_generic)
            }
        }
    }
}
