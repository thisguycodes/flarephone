package codes.thisguy.apps.flarephone.backend

import java.io.IOException
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

internal const val CODE_INVALID_RESPONSE = "invalid_response"

/** Builds the exception for a non-2xx response from its status and (possibly absent) error body. */
internal fun backendExceptionOf(httpStatus: Int, errorBody: String?, cause: Throwable? = null): BackendException {
    val error = errorBody?.takeIf { it.isNotBlank() }?.let {
        try {
            BackendJson.decodeFromString(ApiError.serializer(), it)
        } catch (e: SerializationException) {
            null
        }
    }
    val code = error?.code ?: when (httpStatus) {
        401 -> BackendException.UNAUTHORIZED
        501 -> BackendException.NOT_SUPPORTED
        else -> "http_$httpStatus"
    }
    return BackendException(httpStatus, code, error?.message?.takeIf { it.isNotEmpty() } ?: "HTTP $httpStatus", cause, error?.challenge)
}

internal fun networkException(cause: Throwable): BackendException =
    BackendException(0, BackendException.NETWORK, cause.message ?: "network error", cause)

/** Maps everything Retrofit/OkHttp/kotlinx.serialization can throw to [BackendException]. */
internal fun Throwable.toBackendException(): BackendException = when (this) {
    is BackendException -> this
    is HttpException -> {
        val body = try {
            response()?.errorBody()?.string()
        } catch (e: IOException) {
            null
        }
        backendExceptionOf(code(), body, this)
    }
    is IOException -> networkException(this)
    // SerializationException (malformed body) and Retrofit's null-body KotlinNullPointerException.
    else -> BackendException(0, CODE_INVALID_RESPONSE, message ?: "invalid response", this)
}

/**
 * A failure that says nothing definite about the request: transport trouble, a timeout, rate
 * limiting or a server error. The request may or may not have been applied, and repeating it
 * (under the same id) is the way to find out. So is a 401: the token could not be renewed just now, or
 * the user has to sign in again; either way the request comes later.
 */
internal val BackendException.isTransient: Boolean
    get() = code == BackendException.NETWORK || httpStatus == 401 || httpStatus == 408 || httpStatus == 429 ||
        (httpStatus >= 500 && httpStatus != 501)
