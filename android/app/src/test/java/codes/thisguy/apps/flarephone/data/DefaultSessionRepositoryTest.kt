package codes.thisguy.apps.flarephone.data

import android.app.Application
import android.content.Context
import codes.thisguy.apps.flarephone.backend.BackendException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DefaultSessionRepositoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend()
    private val tokens = FakeTokenStore()
    private var cleared = 0
    private var clearFails = false

    /** The token at the time of each request to end the call. */
    private val callEndedWith = mutableListOf<String?>()
    private var onEndCall: suspend () -> Unit = {}

    // Unconfined: the start-up refresh finishes inside the constructor.
    private fun repository() = DefaultSessionRepository(
        context,
        backend,
        tokens,
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        endCall = {
            callEndedWith += tokens.token.value
            onEndCall()
        },
        clearLocalData = {
            check(!clearFails) { "disk full" }
            cleared++
        },
    )

    @Test
    fun `login stores the token and selects the first voice line`() = runBlocking {
        val repository = repository()
        assertEquals(SessionState.LoggedOut, repository.state.value)

        repository.login("alice", "secret")

        val state = repository.state.value as SessionState.LoggedIn
        assertEquals("line1", state.selectedLineId)
        assertEquals("line1", repository.selectedLine?.id)
        assertEquals("token", tokens.token.value)
    }

    @Test
    fun `failed login stays logged out`() = runBlocking {
        val repository = repository()
        try {
            repository.login("alice", "wrong")
            fail("expected BackendException")
        } catch (e: BackendException) {
            assertEquals(BackendException.UNAUTHORIZED, e.code)
        }
        assertEquals(SessionState.LoggedOut, repository.state.value)
        assertNull(tokens.token.value)
    }

    @Test
    fun `state and selected line survive a restart`() = runBlocking {
        val first = repository()
        first.login("alice", "secret")
        first.selectLine("line2")

        backend.accountError = FakeBackend.networkError()
        val second = repository()

        val state = second.state.value as SessionState.LoggedIn
        assertEquals("line2", state.selectedLineId)
        assertEquals(backend.account, state.account)
    }

    @Test
    fun `restart refreshes the account in the background`() = runBlocking {
        repository().login("alice", "secret")
        backend.account = backend.account.copy(displayName = "Renamed", lines = backend.account.lines.take(1))

        val state = repository().state.value as SessionState.LoggedIn

        assertEquals("Renamed", state.account.displayName)
        assertEquals("line1", state.selectedLineId)
    }

    @Test
    fun `losing the token while the app runs logs out and wipes the user's data`() = runBlocking {
        val repository = repository()
        repository.login("alice", "secret")
        assertEquals(0, cleared)

        // What the HTTP layer does on a 401.
        tokens.clear()

        assertEquals(SessionState.LoggedOut, repository.state.value)
        assertEquals(1, cleared)
        assertEquals(0, backend.logouts)
        assertEquals(SessionState.LoggedOut, repository().state.value)
        assertEquals(1, cleared)
    }

    @Test
    fun `data left behind by an interrupted logout is wiped at the next start`() = runBlocking {
        repository().login("alice", "secret")
        val nextProcess = FakeTokenStore()

        val repository = DefaultSessionRepository(
            context, backend, nextProcess, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            endCall = {}, clearLocalData = { cleared++ },
        )

        assertEquals(SessionState.LoggedOut, repository.state.value)
        assertEquals(1, cleared)
    }

    @Test
    fun `logout clears everything even when the backend cannot be reached`() = runBlocking {
        val repository = repository()
        repository.login("alice", "secret")
        backend.onLogout = { throw FakeBackend.networkError() }

        repository.logout()

        assertEquals(1, backend.logouts)
        assertEquals(SessionState.LoggedOut, repository.state.value)
        assertNull(tokens.token.value)
        assertEquals(1, cleared)
        assertEquals(SessionState.LoggedOut, repository().state.value)
    }

    @Test
    fun `data that could not be wiped is wiped before the next login, or nobody signs in`() = runBlocking {
        val repository = repository()
        repository.login("alice", "secret")
        clearFails = true
        repository.logout()
        assertEquals(SessionState.LoggedOut, repository.state.value)

        try {
            repository.login("bob", "secret")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals(1, backend.logins.size)
        }
        assertEquals(SessionState.LoggedOut, repository.state.value)

        clearFails = false
        repository.login("bob", "secret")
        assertEquals(1, cleared)
        assertTrue(repository.state.value is SessionState.LoggedIn)
    }

    @Test
    fun `logout ends the call before it revokes the token`() = runBlocking {
        val repository = repository()
        repository.login("alice", "secret")
        backend.onLogout = {
            assertEquals(listOf<String?>("token"), callEndedWith)
            assertEquals("token", tokens.token.value)
        }
        repository.logout()
        assertEquals(1, backend.logouts)
        assertNull(tokens.token.value)
    }

    @Test
    fun `while the call is being ended the user is signed out and the next login waits`() = runBlocking {
        val repository = repository()
        repository.login("alice", "secret")
        lateinit var nextLogin: Job
        onEndCall = {
            // A push or dial request arriving now finds nobody signed in.
            assertEquals(SessionState.LoggedOut, repository.state.value)
            nextLogin = launch(Dispatchers.Unconfined) { repository.login("bob", "secret") }
            assertEquals(1, backend.logins.size)
        }

        repository.logout()
        nextLogin.join()

        assertEquals(1, cleared)
        assertEquals("token", tokens.token.value)
        assertTrue(repository.state.value is SessionState.LoggedIn)
    }
}
