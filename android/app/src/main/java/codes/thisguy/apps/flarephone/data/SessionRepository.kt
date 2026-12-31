package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.TokenStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

sealed interface SessionState {
    data object LoggedOut : SessionState

    /** [selectedLineId] is what the user chose; the backend may have taken that line away since. */
    data class LoggedIn(val account: Account, val selectedLineId: String?) : SessionState {
        /** The line for new calls and messages. Null if the account has none. */
        val line: Line?
            get() = account.lines.firstOrNull { it.id == selectedLineId } ?: account.lines.firstOrNull()
    }
}

interface SessionRepository {
    val state: StateFlow<SessionState>

    /** With an ID token from Google. */
    suspend fun login(idToken: String)

    /** Erases the app's data, which closes the app. */
    suspend fun logout()

    /** Re-reads the account, and with it the lines, from the backend. */
    suspend fun refreshAccount()
    fun selectLine(lineId: String)
}

/** [clearAppData] is Android's "clear storage": it stops the process, so nothing of the user is left. */
class DefaultSessionRepository(
    context: Context,
    private val backend: BackendApi,
    private val tokenStore: TokenStore,
    /** Never throws. */
    private val forgetGoogleAccount: suspend () -> Unit,
    private val clearAppData: () -> Unit,
) : SessionRepository {

    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(restore())
    override val state: StateFlow<SessionState> = _state.asStateFlow()

    override suspend fun login(idToken: String) {
        tokenStore.login = backend.login(LoginRequest(idToken))
        try {
            publish(backend.getAccount())
        } catch (e: Throwable) {
            tokenStore.login = null
            throw e
        }
    }

    override suspend fun logout() = withContext(NonCancellable) {
        // First, so that no new call starts.
        _state.value = SessionState.LoggedOut
        withTimeoutOrNull(LOGOUT_LIMIT_MS) {
            launch { forgetGoogleAccount() }
            try {
                backend.logout()
            } catch (e: BackendException) {
                Log.w("SessionRepository", "Logout at the backend failed", e)
            }
        }
        clearAppData()
    }

    override suspend fun refreshAccount() {
        val account = backend.getAccount()
        // The user may have signed out meanwhile.
        if (_state.value is SessionState.LoggedIn) publish(account)
    }

    private fun publish(account: Account) {
        prefs.edit { putString(KEY_ACCOUNT, BackendJson.encodeToString(account)) }
        _state.value = SessionState.LoggedIn(account, prefs.getString(KEY_SELECTED_LINE, null))
    }

    override fun selectLine(lineId: String) {
        val current = _state.value as? SessionState.LoggedIn ?: return
        prefs.edit { putString(KEY_SELECTED_LINE, lineId) }
        _state.value = current.copy(selectedLineId = lineId)
    }

    private fun restore(): SessionState {
        val stored = prefs.getString(KEY_ACCOUNT, null) ?: return SessionState.LoggedOut
        val account = try {
            BackendJson.decodeFromString<Account>(stored).takeIf { tokenStore.login != null }
        } catch (e: SerializationException) {
            null
        }
        if (account == null) {
            // Written by a version that stored it differently. Nobody may sign in on top of this user's data.
            clearAppData()
            return SessionState.LoggedOut
        }
        return SessionState.LoggedIn(account, prefs.getString(KEY_SELECTED_LINE, null))
    }

    private companion object {
        const val KEY_ACCOUNT = "account_json"
        const val KEY_SELECTED_LINE = "selected_line_id"
        const val LOGOUT_LIMIT_MS = 3_000L
    }
}
