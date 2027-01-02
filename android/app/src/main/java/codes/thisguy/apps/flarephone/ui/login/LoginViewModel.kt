package codes.thisguy.apps.flarephone.ui.login

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.IntegrityUnavailableException
import codes.thisguy.apps.flarephone.backend.NotSignedInByGoogleException
import codes.thisguy.apps.flarephone.data.OtherAccountException
import codes.thisguy.apps.flarephone.data.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * [detail] is what the text of [error] names: an address, or Google's reason. [otherPhone]: the user has just signed in,
 * and another phone may have the history that is missing here.
 */
data class LoginUiState(
    val loading: Boolean = false,
    @StringRes val error: Int? = null,
    val detail: String = "",
    val otherPhone: Boolean = false,
)

class LoginViewModel(
    private val session: SessionRepository,
    private val googleIdToken: suspend (activity: Context) -> String,
    private val prepareIntegrity: (Context) -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    /** The user has been offered that phone's messages. */
    fun otherPhoneShown() = _state.update { it.copy(otherPhone = false) }

    fun onOpen(context: Context) = prepareIntegrity(context)

    fun signIn(activity: Context) {
        if (_state.value.loading) return
        _state.value = LoginUiState(loading = true)
        viewModelScope.launch {
            _state.value = try {
                LoginUiState(otherPhone = session.login(googleIdToken(activity)))
            } catch (e: OtherAccountException) {
                LoginUiState(error = R.string.login_error_other_account, detail = e.email)
            } catch (e: NotSignedInByGoogleException) {
                LoginUiState(error = R.string.login_error_google, detail = e.message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Login", "Sign-in failed", e)
                LoginUiState(error = messageFor(e))
            }
        }
    }

    private fun messageFor(e: Exception): Int = when {
        e is IntegrityUnavailableException -> R.string.login_error_google_unavailable
        e !is BackendException -> R.string.error_generic
        e.code == BackendException.NETWORK -> R.string.login_error_network
        e.code == BackendException.NOT_ALLOWED -> R.string.login_error_not_allowed
        e.code == BackendException.INTEGRITY_FAILED -> R.string.login_error_integrity_failed
        e.httpStatus == 503 -> R.string.login_error_google_unavailable
        else -> R.string.error_generic
    }
}
