package codes.thisguy.apps.flarephone.backend

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * `GET calls/{callId}/events` as a cold flow: each collection opens one WebSocket. The flow
 * completes after an `ended` state event; any other way of losing the socket (transport failure,
 * failed upgrade, or the server closing early) fails it with [BackendException].
 *
 * [client] must carry the auth interceptor, which also applies to the upgrade request.
 */
internal class CallEventsSocket(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val pingEveryMs: Long = 20_000,
) {

    fun events(callId: String): Flow<CallEvent> = callbackFlow {
        val url = baseUrl.newBuilder()
            .addPathSegment("calls")
            .addPathSegment(callId)
            .addPathSegment("events")
            .build()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val event = try {
                    BackendJson.decodeFromString(CallEvent.serializer(), text)
                } catch (e: SerializationException) {
                    return // the answer to a ping, or an event type this build does not know
                }
                trySend(event)
                if (event is CallEvent.State && event.state == CallState.ENDED) {
                    webSocket.close(NORMAL_CLOSURE, null)
                    close()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(NORMAL_CLOSURE, null)
                // No-op if the flow already completed on an `ended` event.
                close(BackendException(0, BackendException.NETWORK, "call event stream closed ($code)"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val error = if (response != null && response.code != SWITCHING_PROTOCOLS) {
                    val body = try {
                        response.body.string()
                    } catch (e: IOException) {
                        null
                    }
                    backendExceptionOf(response.code, body, t)
                } else {
                    networkException(t)
                }
                close(error)
            }
        }
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener)
        // The backend's sign that this phone still has the call. It does not see OkHttp's own pings.
        launch {
            while (true) {
                delay(pingEveryMs)
                socket.send("ping")
            }
        }
        awaitClose { socket.cancel() }
    }.buffer(Channel.UNLIMITED)

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val SWITCHING_PROTOCOLS = 101
    }
}
