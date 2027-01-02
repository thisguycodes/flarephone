package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.KeystoreFile
import codes.thisguy.apps.flarephone.KeystoreKey
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.data.encryptTo
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RetrofitBackendApiTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var identity: Identity
    private lateinit var tokens: TokenRenewal
    private lateinit var api: RetrofitBackendApi

    @Before
    fun setUp() {
        server.start()
        identity = Identity(KeystoreFile(File(folder.root, "identity"), KeystoreKey.PUSH, TestEncryption), File(folder.root, "identity.json"))
        identity.signedIn("token.1.first")
        api = RetrofitBackendApi.create(server.url("/v1").toString(), backendClient(identity) { tokens.tokenAfter(it) })
        tokens = TokenRenewal(identity, api)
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

    @Test
    fun `login sends the ID token without a bearer token`() = runBlocking {
        server.enqueue(json("""{"token":"token-2","otherDevices":true}"""))

        val login = LoginRequest("id-token", "device-1", "public", "content")
        assertEquals(LoginResponse("token-2", otherDevices = true), api.login(login))

        val request = take()
        assertEquals("/v1/auth/google", request.url.encodedPath)
        assertNull(request.headers["Authorization"])
        assertEquals(login, BackendJson.decodeFromString(LoginRequest.serializer(), request.text()))
    }

    @Test
    fun `calls and messages are created under the id the app chose`() = runBlocking {
        server.enqueue(json("""{"sdpAnswer":"v=0"}"""))
        server.enqueue(json("{}"))

        assertEquals("v=0", api.placeCall("call-1", PlaceCallRequest("line-1", "+12025550123", "offer")).sdpAnswer)
        api.sendMessage("msg-1", SendMessageRequest("line-1", listOf("+12025550123"), "hi", attempt = 1), emptyList())

        val call = take()
        assertEquals("PUT", call.method)
        assertEquals("/v1/calls/call-1", call.url.encodedPath)
        assertEquals("""{"lineId":"line-1","to":"+12025550123","sdpOffer":"offer"}""", call.text())
        val message = take()
        assertEquals("PUT", message.method)
        assertEquals("/v1/messages/msg-1", message.url.encodedPath)
        assertEquals("""{"lineId":"line-1","to":["+12025550123"],"text":"hi","attempt":1}""", message.text())
    }

    @Test
    fun `paths and empty responses`() = runBlocking {
        repeat(4) { server.enqueue(noContent()) }
        server.enqueue(json("""{"sdpAnswer":"v=0"}"""))
        server.enqueue(json("""{"publicKeys":["one","two"]}"""))

        api.hangupCall("call 1", HangupRequest())
        api.hangupCall("call-1", HangupRequest(HangupReason.BUSY))
        api.answerMedia("call-1", SdpAnswer("v=1"))
        api.logout()
        assertEquals("v=0", api.answerCall("call-1", SdpOffer("offer")).sdpAnswer)
        assertEquals(listOf("one", "two"), api.publicKeys())

        val hangup = take()
        assertEquals("/v1/calls/call%201/hangup", hangup.url.encodedPath)
        assertEquals("{}", hangup.text())
        assertEquals("""{"reason":"busy"}""", take().text())
        val media = take()
        assertEquals("/v1/calls/call-1/media/answer", media.url.encodedPath)
        assertEquals("""{"sdpAnswer":"v=1"}""", media.text())
        val logout = take()
        assertEquals("/v1/auth/logout", logout.url.encodedPath)
        assertEquals("Bearer token.1.first", logout.headers["Authorization"])
        val answer = take()
        assertEquals("/v1/calls/call-1/answer", answer.url.encodedPath)
        assertEquals("""{"sdpOffer":"offer"}""", answer.text())
        take().run { assertEquals("GET /v1/keys", "$method ${url.encodedPath}") }
    }

    @Test
    fun `sign-in answers a challenge`() = runBlocking {
        server.enqueue(json("""{"code":"integrity_required","challenge":"hash"}""", code = 403))
        server.enqueue(json("""{"token":"token-2","otherDevices":true}"""))
        val login = LoginRequest("id-token", "device-1", "public", "content")

        assertEquals("hash", expectError(403, BackendException.INTEGRITY_REQUIRED) { api.login(login) }.challenge)
        assertEquals("token-2", api.login(login.copy(integrityToken = "verdict")).token)

        assertEquals("""{"idToken":"id-token","deviceId":"device-1","publicKey":"public","contentKey":"content"}""", take().text())
        assertEquals(
            """{"idToken":"id-token","deviceId":"device-1","publicKey":"public","contentKey":"content","integrityToken":"verdict"}""", take().text(),
        )
    }

    @Test
    fun `renewal is sent with the current token`() = runBlocking {
        server.enqueue(noContent())
        api.renewToken(RenewRequest("token-2"))
        val request = take()
        assertEquals("POST /v1/auth/renew", "${request.method} ${request.url.encodedPath}")
        assertEquals("Bearer token.1.first", request.headers["Authorization"])
        assertEquals("""{"nextToken":"token-2"}""", request.text())
    }

    @Test
    fun `the queue is read and confirmed`() = runBlocking {
        server.enqueue(json("""{"entries":[{"number":7,"previous":5,"keyId":"k1","payload":"c2VhbGVk","contentKeyId":"k2","content":"dGV4dA=="}],"more":true,"renew":false}"""))
        server.enqueue(json("""{"entries":[],"more":false,"renew":true}"""))
        server.enqueue(json("""{"rotate":true}"""))
        server.enqueue(json("{}"))

        val page = api.readQueue(QueueRequest(5, "public", "content", "fid-1"))
        assertEquals(QueuePage(listOf(QueueEntry(7, 5, "k1", "c2VhbGVk", "k2", "dGV4dA==")), more = true, renew = false), page)
        assertTrue(api.readQueue(QueueRequest(7, "public", null)).renew)
        assertTrue(api.confirmQueue(ConfirmRequest(7, "public", "content")).rotate)
        assertNull(api.markRead(ReadRequest(listOf("m1", "m2"))).entry)

        val sent = List(4) { take().let { "${it.method} ${it.url.encodedPath} ${it.text()}" } }
        assertEquals(
            listOf(
                """POST /v1/queue {"after":5,"publicKey":"public","contentKey":"content","installationId":"fid-1"}""",
                """POST /v1/queue {"after":7,"publicKey":"public"}""",
                """POST /v1/queue/confirm {"number":7,"publicKey":"public","contentKey":"content"}""",
                """POST /v1/messages/read {"messageIds":["m1","m2"]}""",
            ),
            sent,
        )
    }

    @Test
    fun `a file is written as it comes`() = runBlocking<Unit> {
        val body = okio.Buffer().write(byteArrayOf(0, -1, 7))
        server.enqueue(MockResponse.Builder().body(body).build())
        server.enqueue(json("""{"code":"not_found"}""", code = 404))

        val file = ByteArrayOutputStream()
        api.downloadFile(7, 0, file)
        assertEquals(listOf<Byte>(0, -1, 7), file.toByteArray().toList())
        assertEquals("/v1/queue/7/files/0", take().url.encodedPath)
        expectError(404, "not_found") { api.downloadFile(7, 1, file) }
    }

    @Test
    fun `error bodies map to BackendException codes`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"call_gone","message":"caller hung up"}""", code = 409))
        server.enqueue(MockResponse.Builder().code(501).build())
        server.enqueue(MockResponse.Builder().code(500).body("<html>oops</html>").build())
        server.enqueue(json("""{"code":"line_busy"}""", code = 409))

        val gone = expectError(409, BackendException.CALL_GONE) { api.answerCall("call-1", SdpOffer("offer")) }
        assertEquals("caller hung up", gone.message)
        expectError(501, BackendException.NOT_SUPPORTED) { api.sendDtmf("call-1", DtmfRequest("1")) }
        expectError(500, "http_500") { api.sendDtmf("call-1", DtmfRequest("1")) }
        expectError(409, BackendException.LINE_BUSY) { api.placeCall("c", PlaceCallRequest("line-1", "+1", "offer")) }
    }

    @Test
    fun `transport failures and malformed bodies map to network and invalid_response`() = runBlocking<Unit> {
        server.enqueue(json("""{"sdpAnswer":42}"""))
        expectError(0, "invalid_response") { api.answerCall("call-1", SdpOffer("offer")) }

        server.close()
        expectError(0, BackendException.NETWORK) { api.logout() }
    }

    /** Knows the tokens; everything else gets [reply]. */
    private fun requireTokens(renewalStatus: Int = 204, reply: (RecordedRequest) -> MockResponse) {
        var valid = "token.1.newer"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                if (request.url.encodedPath == "/v1/auth/renew") {
                    if (renewalStatus == 204) valid = BackendJson.decodeFromString<RenewRequest>(request.text()).nextToken
                    MockResponse.Builder().code(renewalStatus).build()
                } else if (request.headers["Authorization"] != "Bearer $valid") {
                    json("""{"code":"unauthorized"}""", code = 401)
                } else {
                    reply(request)
                }
            }
        }
    }

    private var taken = 0

    /** Those since the last time. */
    private fun requests() = List(server.requestCount - taken) { take() }.also { taken = server.requestCount }

    @Test
    fun `a refused request, upload or event stream is repeated with a new token`() = runBlocking {
        val bytes = ByteArray(100_000) { (it % 251).toByte() }
        val file = folder.newFile()
        val key = bytes.inputStream().encryptTo(file)
        val message = SendMessageRequest("line-1", listOf("+12025550123"), attempt = 1)
        val uses = listOf<suspend () -> Unit>(
            { api.hangupCall("c1", HangupRequest()) },
            { api.sendMessage("m1", message, listOf(MessageFile(file, key, "image/png", null))) },
            { withTimeout(10_000) { api.callEvents("c1").toList() } },
        )
        for (use in uses) {
            requireTokens { request ->
                when {
                    request.url.encodedPath.endsWith("events") -> webSocket { it.send("""{"type":"state","state":"ended"}""") }
                    request.method == "PUT" -> json("{}")
                    else -> noContent()
                }
            }
            use()
            val (refused, renewal, repeated) = requests().also { assertEquals(3, it.size) }
            assertEquals("/v1/auth/renew", renewal.url.encodedPath)
            assertEquals(refused.headers["Authorization"], renewal.headers["Authorization"])
            assertEquals("Bearer ${identity.token.value}", repeated.headers["Authorization"])
            assertEquals(refused.url, repeated.url)
            assertEquals(refused.body, repeated.body)
        }
    }

    @Test
    fun `requests that are refused together renew the token once`() = runBlocking {
        requireTokens { noContent() }
        // As many as OkHttp has under way at the same time, and some that wait for a place.
        withTimeout(20_000) { List(8) { async(Dispatchers.IO) { api.hangupCall("c$it", HangupRequest()) } }.awaitAll() }
        assertEquals(1, requests().count { it.url.encodedPath == "/v1/auth/renew" })
        assertTrue(identity.token.value!!.startsWith("token.2."))
    }

    @Test
    fun `only a refused renewal ends the sign-in`() = runBlocking<Unit> {
        requireTokens(renewalStatus = 503) { noContent() }
        expectError(401, BackendException.UNAUTHORIZED) { api.logout() }
        val sent = requests()
        // Left alone: a sign-out needs no new token.
        assertEquals(1, sent.size)

        expectError(401, BackendException.UNAUTHORIZED) { api.hangupCall("c1", HangupRequest()) }
        assertEquals("token.1.first", identity.token.value)
        val next = BackendJson.decodeFromString<RenewRequest>(requests().last().text()).nextToken

        requireTokens(renewalStatus = 401) { noContent() }
        expectError(401, BackendException.UNAUTHORIZED) { api.hangupCall("c1", HangupRequest()) }
        // The same successor as before: the first try may have arrived.
        assertEquals(next, BackendJson.decodeFromString<RenewRequest>(requests().last().text()).nextToken)
        assertNull(identity.token.value)

        expectError(401, BackendException.UNAUTHORIZED) { api.hangupCall("c1", HangupRequest()) }
        assertNull(requests().single().headers["Authorization"])
    }

    @Test
    fun `without a network the token stays`() = runBlocking<Unit> {
        server.close()
        expectError(0, BackendException.NETWORK) { tokens.renew() }
        assertEquals("token.1.first", identity.token.value)
    }

    @Test
    fun `a new token that is refused as well is not tried for ever`() = runBlocking<Unit> {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.url.encodedPath == "/v1/auth/renew") noContent() else MockResponse.Builder().code(401).build()
        }
        expectError(401, BackendException.UNAUTHORIZED) { api.hangupCall("c1", HangupRequest()) }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `wrong credentials and other errors renew nothing`() = runBlocking<Unit> {
        server.enqueue(json("""{"code":"unauthorized"}""", code = 401))
        expectError(401, BackendException.UNAUTHORIZED) { api.login(LoginRequest("expired", "device-1", "public", null)) }
        for (status in listOf(400, 403, 404, 429, 500)) {
            server.enqueue(MockResponse.Builder().code(status).build())
            expectError(status, "http_$status") { api.hangupCall("c1", HangupRequest()) }
        }
        assertEquals(6, server.requestCount)
        assertEquals("token.1.first", identity.token.value)
    }

    @Test
    fun `files travel with the message`() = runBlocking {
        val bytes = ByteArray(300) { (it % 251).toByte() }
        // Encrypted here, but not for the backend.
        val file = File.createTempFile("cat", null)
        val key = bytes.inputStream().encryptTo(file)
        server.enqueue(json("""{"entry":{"number":7,"previous":5,"keyId":"k1","payload":"c2VhbGVk"}}"""))

        val message = SendMessageRequest("line-1", listOf("+12025550123"), attempt = 2)
        val receipt = api.sendMessage("msg-1", message, listOf(MessageFile(file, key, "image/png", "cat.png")))
        file.delete()
        assertEquals(QueueEntry(7, 5, "k1", "c2VhbGVk"), receipt.entry)

        val request = take()
        assertEquals("PUT", request.method)
        assertEquals("/v1/messages/msg-1", request.url.encodedPath)
        assertTrue(request.headers["Content-Type"]!!.startsWith("multipart/form-data"))
        val body = request.body!!
        assertTrue(body.utf8().contains("name=\"message\""))
        assertTrue(body.utf8().contains("""{"lineId":"line-1","to":["+12025550123"],"attempt":2}"""))
        assertTrue(body.utf8().contains("name=\"file\"; filename=\"cat.png\""))
        assertTrue(body.utf8().contains("Content-Type: image/png"))
        assertTrue(body.indexOf(bytes) > 0)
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
                socket.send("""{"type":"media_offer","sdpOffer":"v=0"}""")
                socket.send("""{"type":"state","state":"ended","endReason":"remote_hangup"}""")
                socket.send("""{"type":"state","state":"ringing"}""")
            },
        )

        val events = withTimeout(10_000) { api.callEvents("call-1").toList() }

        assertEquals(
            listOf(
                CallEvent.State(CallState.DIALING),
                CallEvent.State(CallState.CONNECTED),
                CallEvent.MediaOffer("v=0"),
                CallEvent.State(CallState.ENDED, CallEndReason.REMOTE_HANGUP),
            ),
            events,
        )
        val upgrade = take()
        assertEquals("/v1/calls/call-1/events", upgrade.url.encodedPath)
        assertEquals("Bearer token.1.first", upgrade.headers["Authorization"])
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

    @Test
    fun `the backend gets a ping again and again, and its answer is no event`() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received += text
                webSocket.send("pong")
                if (received.size == 3) webSocket.send("""{"type":"state","state":"ended"}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
        server.enqueue(MockResponse.Builder().webSocketUpgrade(listener).build())
        val socket = CallEventsSocket(backendClient(identity) { null }, server.url("/v1/"), pingEveryMs = 20)
        assertEquals(listOf(CallEvent.State(CallState.ENDED)), withTimeout(10_000) { socket.events("call-1").toList() })
        // One more may have been on its way.
        assertTrue(received.size >= 3)
        assertEquals(setOf("ping"), received.toSet())
    }
}
