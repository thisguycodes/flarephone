package codes.thisguy.apps.flarephone.data

import android.content.Context
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.PrefsTokenStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionRepositoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend()
    private val tokens = PrefsTokenStore(context)
    private var cleared = 0
    private var forgotten = 0

    private fun repository() = DefaultSessionRepository(context, backend, tokens, { forgotten++ }) { cleared++ }

    private val SessionRepository.loggedIn get() = state.value as SessionState.LoggedIn

    @Test
    fun `login stores the token and selects the first line`() = runBlocking {
        val repository = repository()
        assertEquals(SessionState.LoggedOut, repository.state.value)

        repository.login("id-token")

        assertEquals("line1", repository.loggedIn.line?.id)
        assertEquals(LoginResponse("token", "key"), tokens.login)
    }

    @Test
    fun `failed login stays logged out, also when only the account is missing`() = runBlocking {
        val repository = repository()
        backend.accountError = FakeBackend.networkError()
        for (idToken in listOf("other", "id-token")) {
            try {
                repository.login(idToken)
                fail("expected BackendException")
            } catch (e: BackendException) {
                assertEquals(SessionState.LoggedOut, repository.state.value)
                assertNull(tokens.login)
            }
        }
    }

    @Test
    fun `account and selected line survive a restart`() = runBlocking {
        val first = repository()
        first.login("id-token")
        first.selectLine("line2")

        val second = repository()

        assertEquals(backend.account, second.loggedIn.account)
        assertEquals("line2", second.loggedIn.line?.id)
    }

    @Test
    fun `the backend decides which lines there are`() = runBlocking {
        val repository = repository()
        repository.login("id-token")
        repository.selectLine("line2")
        val lines = backend.account.lines

        backend.account = backend.account.copy(lines = lines.take(1))
        repository.refreshAccount()
        assertEquals("line1", repository.loggedIn.line?.id)

        backend.account = backend.account.copy(lines = emptyList())
        repository.refreshAccount()
        assertNull(repository.loggedIn.line)

        // The choice was not forgotten.
        backend.account = backend.account.copy(lines = lines)
        repository.refreshAccount()
        assertEquals("line2", repository.loggedIn.line?.id)
    }

    @Test
    fun `logout tells the backend, then erases the app's data, also when the backend cannot be reached`() = runBlocking {
        val repository = repository()
        repository.login("id-token")
        backend.onLogout = {
            // A push or dial request arriving now finds nobody signed in, and the token is still there.
            assertEquals(SessionState.LoggedOut, repository.state.value)
            assertEquals(LoginResponse("token", "key"), tokens.login)
            assertEquals(0, cleared)
            throw FakeBackend.networkError()
        }

        repository.logout()

        assertEquals(1, backend.logouts)
        assertEquals(1, forgotten)
        assertEquals(1, cleared)

        // A sync that was under way does not sign the user in again.
        repository.refreshAccount()
        assertEquals(SessionState.LoggedOut, repository.state.value)
    }

    @Test
    fun `an account this version cannot read is erased with everything else`() = runBlocking {
        repository().login("id-token")
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putString("account_json", "{}").commit()

        assertEquals(SessionState.LoggedOut, repository().state.value)
        assertEquals(1, cleared)
    }

    @Test
    fun `a sign-in without a push key is erased, since it could never ring`() = runBlocking {
        repository().login("id-token")
        context.getSharedPreferences("backend_token", Context.MODE_PRIVATE).edit().remove("push_key").commit()

        assertEquals(SessionState.LoggedOut, repository().state.value)
        assertEquals(1, cleared)
    }
}
