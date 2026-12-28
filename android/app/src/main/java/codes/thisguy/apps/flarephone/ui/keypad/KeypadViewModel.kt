package codes.thisguy.apps.flarephone.ui.keypad

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class KeypadViewModel(private val sessionRepository: SessionRepository) : ViewModel() {
    private val _state = MutableStateFlow(DialPadState())
    val state: StateFlow<DialPadState> = _state.asStateFlow()
    val session: StateFlow<SessionState> = sessionRepository.state

    fun dispatch(action: DialPadAction) = _state.update { it.reduce(action) }

    fun selectLine(lineId: String) {
        viewModelScope.launch {
            try {
                sessionRepository.selectLine(lineId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Selection is local state; the previous line simply stays selected.
            }
        }
    }
}
