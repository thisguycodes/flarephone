package codes.thisguy.apps.flarephone.backend

import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor

/**
 * The client for everything at the backend. It adds the device token to every request, so it must
 * not be given any other URL. A 401 means that the token is not valid any more: [onUnauthorized].
 */
fun backendClient(tokenStore: TokenStore, logging: Boolean = false, onUnauthorized: () -> Unit): OkHttpClient =
    OkHttpClient.Builder().apply {
        if (logging) {
            addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
        }
        addInterceptor(AuthInterceptor(tokenStore, onUnauthorized))
        // Keeps the call event WebSocket alive through NATs and detects dead peers.
        pingInterval(20, TimeUnit.SECONDS)
    }.build()

private class AuthInterceptor(private val tokenStore: TokenStore, private val onUnauthorized: () -> Unit) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = tokenStore.login?.token
        if (token == null || request.url.encodedPath.endsWith("/auth/google")) return chain.proceed(request)
        val response = chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
        if (response.code == 401) onUnauthorized()
        return response
    }
}
