package codes.thisguy.apps.flarephone.ui.login

import android.content.Context
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.data.FakeSession
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LoginViewModelTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val session = FakeSession()
    private var logins = 0

    private fun signIn(idToken: suspend (Context) -> String?): LoginUiState {
        val viewModel = LoginViewModel(session, idToken)
        viewModel.signIn(context)
        return viewModel.state.value
    }

    @Test
    fun `closing the account picker changes nothing`() {
        session.onLogin = { logins++ }
        assertEquals(LoginUiState(), signIn { null })
        assertEquals(0, logins)
    }

    @Test
    fun `each failure has its message`() {
        fun refused(code: String): LoginUiState {
            session.onLogin = { throw BackendException(0, code, "") }
            return signIn { "id-token" }
        }
        assertEquals(LoginUiState(error = R.string.login_error_not_allowed), refused(BackendException.NOT_ALLOWED))
        assertEquals(LoginUiState(error = R.string.login_error_network), refused(BackendException.NETWORK))
        assertEquals(LoginUiState(error = R.string.error_generic), refused("http_500"))
        assertEquals(LoginUiState(error = R.string.error_generic), signIn { error("no Google here") })
    }
}
