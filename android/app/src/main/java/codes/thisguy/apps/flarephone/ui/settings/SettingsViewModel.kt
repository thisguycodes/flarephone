package codes.thisguy.apps.flarephone.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(private val sessionRepository: SessionRepository) : ViewModel() {
    val session: StateFlow<SessionState> = sessionRepository.state

    private val _busy = MutableStateFlow(false)
    /** True while logging out. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun selectLine(lineId: String) = launchQuietly { sessionRepository.selectLine(lineId) }

    fun refreshAccount() = launchQuietly { sessionRepository.refreshAccount() }

    fun logout() {
        if (_busy.value) return
        _busy.value = true
        launchQuietly {
            try {
                sessionRepository.logout()
            } finally {
                _busy.value = false
            }
        }
    }

    private fun launchQuietly(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Session state is the source of truth; a failed call leaves it unchanged.
            }
        }
    }
}
