package codes.thisguy.apps.flarephone.ui.login

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.IntegrityUnavailableException
import codes.thisguy.apps.flarephone.backend.NotSignedInByGoogleException
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.OtherAccountException
import java.io.IOException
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

    private fun signIn(idToken: suspend (Context) -> String): LoginUiState {
        val viewModel = LoginViewModel(session, idToken) {}
        viewModel.signIn(context)
        return viewModel.state.value
    }

    @Test
    fun `says why Google gave no token, and does not ask the backend`() {
        session.onLogin = { logins++ }
        assertEquals(
            LoginUiState(error = R.string.login_error_google, detail = "[16] reason"),
            signIn { throw NotSignedInByGoogleException("[16] reason") },
        )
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
        assertEquals(LoginUiState(error = R.string.login_error_integrity_failed), refused(BackendException.INTEGRITY_FAILED))
        session.onLogin = { throw BackendException(503, "unavailable", "") }
        assertEquals(LoginUiState(error = R.string.login_error_google_unavailable), signIn { "id-token" })
        session.onLogin = { throw IntegrityUnavailableException(IOException()) }
        assertEquals(LoginUiState(error = R.string.login_error_google_unavailable), signIn { "id-token" })
        session.onLogin = { throw DriveNotAllowedException() }
        assertEquals(LoginUiState(error = R.string.login_error_drive), signIn { "id-token" })

        session.onLogin = { throw OtherAccountException("thisguy@example.com") }
        assertEquals(LoginUiState(error = R.string.login_error_other_account, detail = "thisguy@example.com"), signIn { "id-token" })
    }

    @Test
    fun `the sign-in waits for the answer about Drive, which is asked for once`() {
        val question = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        session.onLogin = { ask ->
            ask(question)
            logins++
        }
        val viewModel = LoginViewModel(session, { "id-token" }) {}
        viewModel.signIn(context)
        assertEquals(LoginUiState(loading = true, driveQuestion = question), viewModel.state.value)
        viewModel.onDriveAsked()
        assertEquals(LoginUiState(loading = true) to 0, viewModel.state.value to logins)
        viewModel.onDriveAnswered()
        assertEquals(LoginUiState(signedIn = true) to 1, viewModel.state.value to logins)
        viewModel.onPasskeyAsked()
        assertEquals(LoginUiState(), viewModel.state.value)
    }
}
