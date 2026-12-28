package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.util.Log
import androidx.work.WorkManager
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.TokenStore
import codes.thisguy.apps.flarephone.messaging.MessageFiles
import codes.thisguy.apps.flarephone.push.UserWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * [clearLocalData] wipes everything that belongs to the signed-in user (database, media files,
 * background work). The default covers the production wiring; tests substitute their own.
 */
class DefaultSessionRepository(
    context: Context,
    private val backend: BackendApi,
    private val tokenStore: TokenStore,
    private val appScope: CoroutineScope,
    /** Ends a call in progress; runs before the token goes, which the backend request needs. */
    private val endCall: suspend () -> Unit,
    private val clearLocalData: suspend () -> Unit = { clearUserData(context.applicationContext) },
) : SessionRepository {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    private val _state = MutableStateFlow(restore())
    override val state: StateFlow<SessionState> = _state.asStateFlow()

    override val selectedLine: Line?
        get() = (_state.value as? SessionState.LoggedIn)?.let { s ->
            s.account.lines.firstOrNull { it.id == s.selectedLineId }
        }

    init {
        // The HTTP layer drops the token on a 401, wherever that surfaced (sync, send, call).
        appScope.launch {
            tokenStore.token.collect { token ->
                // Also at start: the process may have died before the data of the last user was gone.
                if (token == null) clearSession { !hasToken() }
            }
        }
        appScope.launch {
            try {
                refreshAccount()
            } catch (e: BackendException) {
                Log.w(TAG, "Account refresh failed", e)
            }
        }
    }

    override suspend fun login(username: String, password: String) = mutex.withLock {
        // Clearing the data of the last user has failed: nobody signs in on top of it.
        if (prefs.contains(KEY_ACCOUNT)) clearUser()
        tokenStore.save(backend.login(LoginRequest(username, password)).token)
        val account = try {
            backend.getAccount()
        } catch (e: Throwable) {
            tokenStore.clear()
            throw e
        }
        publish(account)
    }

    override suspend fun logout() = clearSession()

    override suspend fun refreshAccount() {
        if (!hasToken()) return
        val account = backend.getAccount()
        // A logout may have completed while the request was in flight.
        mutex.withLock { if (hasToken()) publish(account) }
    }

    override suspend fun selectLine(lineId: String) = mutex.withLock {
        val current = _state.value as? SessionState.LoggedIn ?: return@withLock
        require(current.account.lines.any { it.id == lineId }) { "Unknown line $lineId" }
        prefs.edit().putString(KEY_SELECTED_LINE, lineId).apply()
        _state.value = current.copy(selectedLineId = lineId)
    }

    private fun hasToken() = tokenStore.token.value != null

    private fun restore(): SessionState {
        if (!hasToken()) return SessionState.LoggedOut
        val account = prefs.getString(KEY_ACCOUNT, null)
            ?.let { runCatching { json.decodeFromString(Account.serializer(), it) }.getOrNull() }
            // A token without a cached account: stay logged out until the first refresh succeeds.
            ?: return SessionState.LoggedOut
        return SessionState.LoggedIn(account, pickLine(account, prefs.getString(KEY_SELECTED_LINE, null)))
    }

    private fun publish(account: Account) {
        val previous = (_state.value as? SessionState.LoggedIn)?.selectedLineId
            ?: prefs.getString(KEY_SELECTED_LINE, null)
        val lineId = pickLine(account, previous)
        prefs.edit()
            .putString(KEY_ACCOUNT, json.encodeToString(Account.serializer(), account))
            .putString(KEY_SELECTED_LINE, lineId)
            .apply()
        _state.value = SessionState.LoggedIn(account, lineId)
    }

    private fun pickLine(account: Account, preferred: String?): String? =
        account.lines.firstOrNull { it.id == preferred }?.id
            ?: account.lines.firstOrNull { it.capabilities.voice }?.id
            ?: account.lines.firstOrNull()?.id

    /**
     * Holds the lock throughout, so the next login waits until everything is gone. [stillNeeded]
     * is asked under the lock: the next user may have signed in meanwhile.
     */
    private suspend fun clearSession(stillNeeded: () -> Boolean = { true }) = withContext(NonCancellable) {
        mutex.withLock {
            if (!prefs.contains(KEY_ACCOUNT) || !stillNeeded()) return@withLock
            // First, so that no new call starts while the current one is being ended.
            _state.value = SessionState.LoggedOut
            endCall()
            if (hasToken()) {
                try {
                    backend.logout()
                } catch (e: BackendException) {
                    Log.w(TAG, "Logout at the backend failed", e)
                }
            }
            tokenStore.clear()
            try {
                clearUser()
            } catch (e: Exception) {
                Log.w(TAG, "Clearing local data failed", e)
            }
        }
    }

    /** The account goes last, and only if the rest is gone: it marks that there is something to clear. */
    private suspend fun clearUser() {
        clearLocalData()
        prefs.edit().remove(KEY_ACCOUNT).remove(KEY_SELECTED_LINE).apply()
    }

    companion object {
        private const val TAG = "SessionRepository"
        private const val PREFS = "session"
        private const val KEY_ACCOUNT = "account_json"
        private const val KEY_SELECTED_LINE = "selected_line_id"

        private suspend fun clearUserData(context: Context) = withContext(Dispatchers.IO) {
            // Not initialised in processes/tests that never touched WorkManager.
            if (WorkManager.isInitialized()) {
                WorkManager.getInstance(context).cancelAllWorkByTag(UserWork.TAG)
            }
            AppDatabase.create(context).clearAllTables()
            MessageFiles.deleteAll(context)
        }
    }
}
