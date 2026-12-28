package codes.thisguy.apps.flarephone.backend

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Adds the device token to every request but the login. A 401 means that the token is not valid
 * any more: it is dropped, which ends the session (see `DefaultSessionRepository`).
 */
internal class AuthInterceptor(private val tokenStore: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = tokenStore.token.value
        if (token == null || request.url.encodedPath.endsWith("/auth/login")) return chain.proceed(request)
        val response = chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
        // A late 401 must not end the session of the next user.
        if (response.code == 401 && tokenStore.token.value == token) tokenStore.clear()
        return response
    }
}
