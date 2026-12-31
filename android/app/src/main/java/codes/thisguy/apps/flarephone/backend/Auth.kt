package codes.thisguy.apps.flarephone.backend

import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.logging.HttpLoggingInterceptor

/**
 * The client for everything at the backend. It adds the device token to every request, so it must
 * not be given any other URL. After a 401 it asks [tokenAfter] once for a newer token than the refused one.
 */
fun backendClient(identity: Identity, logging: Boolean = false, tokenAfter: suspend (refused: String) -> String?): OkHttpClient =
    OkHttpClient.Builder().apply {
        if (logging) {
            addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
        }
        addInterceptor(AuthInterceptor(identity))
        authenticator(TokenAuthenticator(tokenAfter))
        // Keeps the call event WebSocket alive through NATs and detects dead peers.
        pingInterval(20, TimeUnit.SECONDS)
    }.build()

private const val AUTHORIZATION = "Authorization"
private const val BEARER = "Bearer "

private fun Request.withToken(token: String) = newBuilder().header(AUTHORIZATION, BEARER + token).build()

private class AuthInterceptor(private val identity: Identity) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = identity.token.value
        if (token == null || request.url.encodedPath.endsWith("/auth/google")) return chain.proceed(request)
        return chain.proceed(request.withToken(token))
    }
}

private class TokenAuthenticator(private val tokenAfter: suspend (String) -> String?) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val request = response.request
        if ("auth" in request.url.pathSegments || response.priorResponse?.code == 401) return null
        val refused = request.header(AUTHORIZATION)?.removePrefix(BEARER) ?: return null
        return runBlocking { tokenAfter(refused) }?.let(request::withToken)
    }
}

/** Replaces the device token by one made here. One at a time: there is only ever one successor. */
class TokenRenewal(private val identity: Identity, private val backend: BackendApi) {
    private val lock = Mutex()

    /** Throws [BackendException]. A 401 here, and only here, ends the sign-in. */
    suspend fun renew() = lock.withLock { replace() }

    /** The token to use after [refused] was; null if there is none for now. */
    suspend fun tokenAfter(refused: String): String? = lock.withLock {
        if (identity.token.value == refused) {
            try {
                replace()
            } catch (e: BackendException) {
                return null
            }
        }
        identity.token.value
    }

    private suspend fun replace() {
        val (token, next) = identity.succession() ?: return
        try {
            backend.renewToken(RenewRequest(next))
        } catch (e: BackendException) {
            if (e.httpStatus == 401) identity.replace(token, null)
            throw e
        }
        identity.replace(token, next)
    }
}

/** What an ID token from Google says about its user. Only the backend checks that it is genuine. */
@Serializable
data class IdTokenClaims(val sub: String, val email: String, val name: String? = null) {
    companion object {
        fun of(idToken: String): IdTokenClaims =
            BackendJson.decodeFromString(Base64.getUrlDecoder().decode(idToken.split('.')[1]).decodeToString())
    }
}
