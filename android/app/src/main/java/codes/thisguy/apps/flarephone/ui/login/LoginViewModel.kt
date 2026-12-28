package codes.thisguy.apps.flarephone.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.data.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LoginError { INVALID_CREDENTIALS, NETWORK, OTHER }

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val loading: Boolean = false,
    val error: LoginError? = null,
) {
    val canSubmit: Boolean get() = !loading && username.isNotBlank() && password.isNotEmpty()
}

class LoginViewModel(private val session: SessionRepository) : ViewModel() {
    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    fun onUsernameChange(value: String) = _state.update { it.copy(username = value, error = null) }
    fun onPasswordChange(value: String) = _state.update { it.copy(password = value, error = null) }

    fun submit() {
        val current = _state.value
        if (!current.canSubmit) return
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val error = try {
                session.login(current.username.trim(), current.password)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendException) {
                when {
                    e.code == BackendException.NETWORK -> LoginError.NETWORK
                    e.code == BackendException.UNAUTHORIZED || e.httpStatus == 401 || e.httpStatus == 403 -> LoginError.INVALID_CREDENTIALS
                    else -> LoginError.OTHER
                }
            } catch (e: Exception) {
                LoginError.OTHER
            }
            _state.update { it.copy(loading = false, error = error, password = if (error == null) "" else it.password) }
        }
    }
}
