package codes.thisguy.apps.flarephone.ui.keypad

import androidx.lifecycle.ViewModel
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class KeypadViewModel(private val sessionRepository: SessionRepository) : ViewModel() {
    private val _state = MutableStateFlow(DialPadState())
    val state: StateFlow<DialPadState> = _state.asStateFlow()
    val session: StateFlow<SessionState> = sessionRepository.state

    fun dispatch(action: DialPadAction) = _state.update { it.reduce(action) }

    fun selectLine(lineId: String) = sessionRepository.selectLine(lineId)
}
