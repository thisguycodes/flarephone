package codes.thisguy.apps.flarephone.data

import android.app.PendingIntent
import android.util.Log
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.IdTokenClaims
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LoginRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class Account(val email: String, val name: String)

sealed interface SessionState {
    data object LoggedOut : SessionState

    data class LoggedIn(
        val account: Account,
        val lines: List<Line>,
        /** What the user chose; the backend may have taken that line away since. */
        val selectedLineId: String?,
        /** The backend has refused the token. What is here can be read, but there are no calls and texts. */
        val signInAgain: Boolean,
        /** Otherwise the user is asked about each call dialled in the phone's own Phone app. */
        val alwaysFlarephone: Boolean = false,
    ) : SessionState {
        /** The line for new calls and messages. Null if the account has none. */
        val line: Line?
            get() = lines.firstOrNull { it.id == selectedLineId } ?: lines.firstOrNull()
    }
}

/** This phone holds the data of somebody else, whose address is [email]. */
class OtherAccountException(val email: String) : Exception("signed in as somebody else")

interface SessionRepository {
    val state: StateFlow<SessionState>

    /**
     * With an ID token from Google. [askForDrive] shows Google's question whether the app may keep its backup
     * in the user's Drive, and returns once it is answered. Throws [OtherAccountException],
     * [DriveNotAllowedException], [BackendException] or [java.io.IOException].
     */
    suspend fun login(idToken: String, askForDrive: suspend (PendingIntent) -> Unit)

    /** Erases the app's data, which closes the app. The backup stays, and the passkey opens it. */
    suspend fun logout()
    fun selectLine(lineId: String)
    fun setAlwaysFlarephone(always: Boolean)
}

class DefaultSessionRepository(
    private val db: AppDatabase,
    private val backend: BackendApi,
    private val identity: Identity,
    private val scope: CoroutineScope,
    private val drive: DriveFiles,
    /** Google Play's answer to a challenge of the backend. Throws [java.io.IOException]. */
    private val integrityToken: suspend (challenge: String) -> String,
    /** Never throws. */
    private val forgetGoogleAccount: suspend () -> Unit,
    /** Stops the process. */
    private val eraseAppData: suspend () -> Unit,
) : SessionRepository {

    private val stored = combine(db.stateDao().observe(), identity.token) { state, token ->
        if (state == null) {
            SessionState.LoggedOut
        } else {
            SessionState.LoggedIn(
                Account(state.email, state.name), state.lines, state.selectedLineId, signInAgain = token == null, state.alwaysFlarephone,
            )
        }
    }

    // Read before anything else happens: a push may have started the app.
    private val _state = MutableStateFlow(runBlocking { stored.first() })
    override val state: StateFlow<SessionState> = _state.asStateFlow()
    private val updates = scope.launch { stored.collect { _state.value = it } }

    override suspend fun login(idToken: String, askForDrive: suspend (PendingIntent) -> Unit) {
        val user = IdTokenClaims.of(idToken)
        val name = user.name ?: user.email
        val owner = db.stateDao().get()
        if (owner != null && owner.ownerId != user.sub) throw OtherAccountException(owner.email)
        identity.claim(user.sub)
        val token = newToken(LoginRequest(idToken, identity.deviceId, identity.publicKey))
        // Only now: somebody who may not use the service is not asked.
        drive.permission(user.email)?.let { question ->
            askForDrive(question)
            if (drive.permission(user.email) != null) throw DriveNotAllowedException()
        }
        identity.signedIn(token)
        if (owner == null) {
            db.stateDao().save(AppState(user.sub, user.email, name, restored = false, lastBackup = System.currentTimeMillis()))
        } else {
            db.stateDao().rename(user.email, name)
        }
        state.first { it is SessionState.LoggedIn && !it.signInAgain }
    }

    /** Every try has a new answer to the challenge: Google empties the verdict of one that is read twice. */
    private suspend fun newToken(request: LoginRequest): String {
        var challenge: String? = null
        var tries = 1
        while (true) {
            try {
                return backend.login(request.copy(integrityToken = challenge?.let { integrityToken(it) })).token
            } catch (e: BackendException) {
                if (e.code == BackendException.INTEGRITY_REQUIRED && challenge == null && e.challenge != null) {
                    challenge = e.challenge
                } else if (e.httpStatus == 503 && tries < LOGIN_TRIES) {
                    tries++
                    delay(LOGIN_PAUSE_MS)
                } else {
                    throw e
                }
            }
        }
    }

    override suspend fun logout() = withContext(NonCancellable) {
        // First, so that no new call starts.
        updates.cancelAndJoin()
        _state.value = SessionState.LoggedOut
        withTimeoutOrNull(LOGOUT_LIMIT_MS) {
            try {
                backend.logout()
            } catch (e: BackendException) {
                Log.w("SessionRepository", "Logout at the backend failed", e)
            }
        }
        withTimeoutOrNull(LOGOUT_LIMIT_MS) { forgetGoogleAccount() }
        eraseAppData()
    }

    override fun selectLine(lineId: String) {
        scope.launch { db.stateDao().selectLine(lineId) }
    }

    override fun setAlwaysFlarephone(always: Boolean) {
        scope.launch { db.stateDao().setAlwaysFlarephone(always) }
    }

    private companion object {
        const val LOGOUT_LIMIT_MS = 3_000L
        const val LOGIN_TRIES = 3
        const val LOGIN_PAUSE_MS = 1_000L
    }
}
