package codes.thisguy.apps.flarephone.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(private val sessionRepository: SessionRepository) : ViewModel() {
    val session: StateFlow<SessionState> = sessionRepository.state

    fun selectLine(lineId: String) = sessionRepository.selectLine(lineId)

    fun logout() {
        viewModelScope.launch { sessionRepository.logout() }
    }
}
