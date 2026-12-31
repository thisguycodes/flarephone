package codes.thisguy.apps.flarephone.ui.login

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.data.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class LoginUiState(val loading: Boolean = false, @StringRes val error: Int? = null)

class LoginViewModel(
    private val session: SessionRepository,
    /** Null if the user changed their mind. */
    private val googleIdToken: suspend (activity: Context) -> String?,
) : ViewModel() {
    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    fun signIn(activity: Context) {
        if (_state.value.loading) return
        _state.value = LoginUiState(loading = true)
        viewModelScope.launch {
            val error = try {
                googleIdToken(activity)?.let { session.login(it) }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Login", "Sign-in failed", e)
                when ((e as? BackendException)?.code) {
                    BackendException.NETWORK -> R.string.login_error_network
                    BackendException.NOT_ALLOWED -> R.string.login_error_not_allowed
                    else -> R.string.error_generic
                }
            }
            _state.value = LoginUiState(error = error)
        }
    }
}
