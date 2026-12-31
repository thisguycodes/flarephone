package codes.thisguy.apps.flarephone.backend

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class RetrofitBackendApiTest {

    private val server = MockWebServer()
    private val tokens = object : TokenStore {
        override var token: String? = "token-1"
    }
    private var refusals = 0
    private lateinit var api: RetrofitBackendApi

    @Before
    fun setUp() {
        server.start()
        api = RetrofitBackendApi.create(server.url("/v1").toString(), backendClient(tokens) { refusals++ })
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun noContent() = MockResponse.Builder().code(204).build()

    private fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request arrived")

    private fun RecordedRequest.text(): String = body?.utf8().orEmpty()

    private inline fun expectError(httpStatus: Int, code: String, block: () -> Unit): BackendException {
        try {
            block()
        } catch (e: BackendException) {
            assertEquals(code, e.code)
            assertEquals(httpStatus, e.httpStatus)
            return e
        }
        fail("expected BackendException($httpStatus, $code)")
        error("unreachable")
    }

    private val accountJson =
        """{"userId":"u","displayName":"Sam","lines":[{"id":"line-1","number":"+12025550100","countryIso":"US","label":"Personal"}]}"""
    private val callJson =
        """{"callId":"call-1","direction":"outbound","lineId":"line-1","from":"+12025550100","to":"+12025550123",
           "state":"dialing","startedAt":42}"""

    @Test
    fun `requests carry the bearer token and parse the body`() = runBlocking {
        server.enqueue(json(accountJson))

        val account = api.getAccount()

        assertEquals("+12025550100", account.lines.single().number)
        val request = take()
        assertEquals("GET", request.method)
        assertEquals("/v1/account", request.url.encodedPath)
        assertEquals("Bearer token-1", request.headers["Authorization"])
    }

    @Test
    fun `login sends credentials without a bearer token`() = runBlocking {
        server.enqueue(json("""{"token":"token-2"}"""))

        assertEquals(LoginResponse("token-2"), api.login(LoginRequest("sam", "pw")))

        val request = take()
        assertEquals("/v1/auth/login", request.url.encodedPath)
        assertNull(request.headers["Authorization"])
        assertEquals(LoginRequest("sam", "pw"), BackendJson.decodeFromString(LoginRequest.serializer(), request.text()))
    }

    @Test
    fun `calls and messages are created under the id the app chose`() = runBlocking {
        server.enqueue(json(callJson))
        server.enqueue(noContent())

        assertEquals(CallState.DIALING, api.placeCall("call-1", PlaceCallRequest("line-1", "+12025550123")).state)
        api.sendMessage("msg-1", SendMessageRequest("line-1", listOf("+12025550123"), "hi"), emptyList())

        val call = take()
        assertEquals("PUT", call.method)
        assertEquals("/v1/calls/call-1", call.url.encodedPath)
        assertEquals("+12025550123", BackendJson.parseToJsonElement(call.text()).jsonObject.getValue("to").jsonPrimitive.content)
        val message = take()
        assertEquals("PUT", message.method)
        assertEquals("/v1/messages/msg-1", message.url.encodedPath)
        assertEquals("""{"lineId":"line-1","to":["+12025550123"],"text":"hi"}""", message.text())
    }

    @Test
    fun `paths, queries and empty responses`() = runBlocking {
        repeat(3) { server.enqueue(noContent()) }
        server.enqueue(json("""{"cursor":"c 1","hasMore":true}"""))
        server.enqueue(json("""{"cursor":"c 2","hasMore":false}"""))
        server.enqueue(json("""{"session":"publish","sdpAnswer":"v=0"}"""))

        api.hangupCall("call 1")
        api.registerDevice("fid-1")
        api.logout()
        assertEquals("c 1", api.getChanges(null).cursor)
        assertEquals(false, api.getChanges("c 1").hasMore)
        assertEquals("v=0", api.offerMedia("call-1", MediaOfferRequest("publish", "offer")).sdpAnswer)

        assertEquals("/v1/calls/call%201/hangup", take().url.encodedPath)
        val register = take()
        assertEquals("PUT", register.method)
        assertEquals("/v1/devices/fid-1", register.url.encodedPath)
        val logout = take()
        assertEquals("/v1/auth/logout", logout.url.encodedPath)
        assertEquals("Bearer token-1", logout.headers["Authorization"])
        assertNull(take().url.query)
        val changes = take()
        assertEquals("/v1/changes", changes.url.encodedPath)
        assertEquals("c 1", changes.url.queryParameter("since"))
        assertEquals("/v1/calls/call-1/media", take().url.encodedPath)
    }

    @Test
    fun `error bodies map to BackendException codes`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"call_gone","message":"caller hung up"}""", code = 409))
        server.enqueue(MockResponse.Builder().code(501).build())
        server.enqueue(MockResponse.Builder().code(500).body("<html>oops</html>").build())
        server.enqueue(json("""{"code":"line_busy"}""", code = 409))

        val gone = expectError(409, BackendException.CALL_GONE) { api.answerCall("call-1") }
        assertEquals("caller hung up", gone.message)
        expectError(501, BackendException.NOT_SUPPORTED) { api.sendDtmf("call-1", DtmfRequest("1")) }
        expectError(500, "http_500") { api.sendDtmf("call-1", DtmfRequest("1")) }
        expectError(409, BackendException.LINE_BUSY) { api.placeCall("c", PlaceCallRequest("line-1", "+1")) }
    }

    @Test
    fun `transport failures and malformed bodies map to network and invalid_response`() = runBlocking<Unit> {
        server.enqueue(json("""{"callId":42}"""))
        expectError(0, "invalid_response") { api.getCall("call-1") }

        server.close()
        expectError(0, BackendException.NETWORK) { api.getAccount() }
    }

    @Test
    fun `a 401 is reported, also on the event stream`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"unauthorized"}""", code = 401))
        expectError(401, BackendException.UNAUTHORIZED) { api.getAccount() }
        assertEquals(1, refusals)

        server.enqueue(json("""{"code":"unauthorized"}""", code = 401))
        expectError(401, BackendException.UNAUTHORIZED) { withTimeout(10_000) { api.callEvents("call-1").toList() } }
        assertEquals(2, refusals)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `wrong credentials and other errors do not count as a refused token`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"unauthorized"}""", code = 401))
        expectError(401, BackendException.UNAUTHORIZED) { api.login(LoginRequest("sam", "wrong")) }
        for (status in listOf(400, 403, 404, 429, 500)) {
            server.enqueue(MockResponse.Builder().code(status).build())
            expectError(status, "http_$status") { api.getAccount() }
        }
        assertEquals(0, refusals)
    }

    @Test
    fun `files travel with the message`() = runBlocking {
        val bytes = ByteArray(300) { (it % 251).toByte() }
        val file = File.createTempFile("cat", null).apply { writeBytes(bytes) }
        server.enqueue(noContent())

        api.sendMessage("msg-1", SendMessageRequest("line-1", listOf("+12025550123")), listOf(MessageFile(file, "image/png", "cat.png")))
        file.delete()

        val request = take()
        assertEquals("PUT", request.method)
        assertEquals("/v1/messages/msg-1", request.url.encodedPath)
        assertTrue(request.headers["Content-Type"]!!.startsWith("multipart/form-data"))
        val body = request.body!!
        assertTrue(body.utf8().contains("name=\"message\""))
        assertTrue(body.utf8().contains("""{"lineId":"line-1","to":["+12025550123"]}"""))
        assertTrue(body.utf8().contains("name=\"file\"; filename=\"cat.png\""))
        assertTrue(body.utf8().contains("Content-Type: image/png"))
        assertTrue(body.indexOf(bytes) > 0)
    }

    @Test
    fun `media has an address at the backend`() {
        assertEquals(server.url("/v1/media/media%2F1").toString(), api.mediaUrl("media/1"))
    }

    // ---- Call event WebSocket -----------------------------------------------------------------

    private fun webSocket(script: (WebSocket) -> Unit) = MockResponse.Builder()
        .webSocketUpgrade(
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = script(webSocket)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            },
        )
        .build()

    @Test
    fun `call events stream until the ended state`() = runBlocking {
        server.enqueue(
            webSocket { socket ->
                socket.send("""{"type":"state","state":"dialing"}""")
                socket.send("""{"type":"quality","mos":4.2}""")
                socket.send("""{"type":"state","state":"connected"}""")
                socket.send("""{"type":"media_offer","session":"subscribe","sdpOffer":"v=0"}""")
                socket.send("""{"type":"state","state":"ended","endReason":"remote_hangup"}""")
                socket.send("""{"type":"state","state":"ringing"}""")
            },
        )

        val events = withTimeout(10_000) { api.callEvents("call-1").toList() }

        assertEquals(
            listOf(
                CallEvent.State(CallState.DIALING),
                CallEvent.State(CallState.CONNECTED),
                CallEvent.MediaOffer("subscribe", "v=0"),
                CallEvent.State(CallState.ENDED, CallEndReason.REMOTE_HANGUP),
            ),
            events,
        )
        val upgrade = take()
        assertEquals("/v1/calls/call-1/events", upgrade.url.encodedPath)
        assertEquals("Bearer token-1", upgrade.headers["Authorization"])
    }

    @Test
    fun `call events fail when the server closes before the call ended`() = runBlocking<Unit> {
        server.enqueue(
            webSocket { socket ->
                socket.send("""{"type":"state","state":"ringing"}""")
                socket.close(1001, "going away")
            },
        )
        val seen = mutableListOf<CallEvent>()

        expectError(0, BackendException.NETWORK) {
            withTimeout(10_000) { api.callEvents("call-1").collect { seen += it } }
        }

        assertEquals(listOf<CallEvent>(CallEvent.State(CallState.RINGING)), seen)
    }

    @Test
    fun `call events fail with the backend error when the upgrade is refused`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"not_found","message":"no such call"}""", code = 404))

        expectError(404, "not_found") { withTimeout(10_000) { api.callEvents("nope").toList() } }
    }

    @Test
    fun `call events fail as network when the socket breaks`() = runBlocking<Unit> {
        server.close()

        expectError(0, BackendException.NETWORK) { withTimeout(10_000) { api.callEvents("call-1").toList() } }
    }
}
