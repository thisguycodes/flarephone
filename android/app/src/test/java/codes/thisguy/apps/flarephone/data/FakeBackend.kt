package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.DeclineRequest
import codes.thisguy.apps.flarephone.backend.DeviceRegistration
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.IceServersResponse
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LineCapabilities
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.MediaAnswerResponse
import codes.thisguy.apps.flarephone.backend.MediaOfferRequest
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.RenegotiateRequest
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.TokenStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Scriptable in-memory [BackendApi] for repository tests. Call-control endpoints are unused. */
class FakeBackend : BackendApi {
    var account = Account(
        userId = "u1",
        displayName = "Test User",
        lines = listOf(
            Line("line1", OWN_NUMBER, "US", "Main", LineCapabilities(voice = true, sms = true, mms = true)),
            Line("line2", "+12025550199", "US", "Second", LineCapabilities(voice = true, sms = true, mms = false)),
        ),
    )
    var accountError: BackendException? = null
    val logins = mutableListOf<LoginRequest>()
    var logouts = 0
    var onLogout: () -> Unit = {}

    /** Pages of GET /changes by cursor (null = first page). */
    val changes = mutableMapOf<String?, ChangesPage>()
    val expiredCursors = mutableSetOf<String>()
    val changeRequests = mutableListOf<String?>()
    var onGetChanges: suspend () -> Unit = {}

    /** Errors thrown by the next sendMessage calls, one per call. */
    val sendErrors = ArrayDeque<BackendException>()
    val sendCalls = mutableListOf<Pair<String, SendMessageRequest>>()

    val uploads = mutableListOf<ByteArray>()
    var downloads = 0

    override suspend fun login(request: LoginRequest): LoginResponse {
        logins += request
        if (request.password != "secret") throw BackendException(401, BackendException.UNAUTHORIZED, "bad credentials")
        return LoginResponse("token")
    }

    override suspend fun logout() {
        logouts++
        onLogout()
    }

    override suspend fun getAccount(): Account {
        accountError?.let { throw it }
        return account
    }

    override suspend fun registerDevice(installationId: String, registration: DeviceRegistration) = Unit
    override suspend fun getIceServers(): IceServersResponse = IceServersResponse(emptyList(), 60)

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): CallInfo = unused()
    override suspend fun getCall(callId: String): CallInfo = unused()
    override suspend fun offerMedia(callId: String, request: MediaOfferRequest): MediaAnswerResponse = unused()
    override suspend fun renegotiateMedia(callId: String, request: RenegotiateRequest): Unit = unused()
    override suspend fun answerCall(callId: String): CallInfo = unused()
    override suspend fun declineCall(callId: String, request: DeclineRequest): Unit = unused()
    override suspend fun hangupCall(callId: String): Unit = unused()
    override suspend fun sendDtmf(callId: String, request: DtmfRequest): Unit = unused()
    override fun callEvents(callId: String): Flow<CallEvent> = emptyFlow()

    override suspend fun getChanges(since: String?): ChangesPage {
        changeRequests += since
        onGetChanges()
        if (since in expiredCursors) throw BackendException(410, BackendException.CURSOR_EXPIRED, "too old")
        return changes[since] ?: ChangesPage(cursor = since ?: "empty", hasMore = false)
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest) {
        sendCalls += messageId to request
        sendErrors.removeFirstOrNull()?.let { throw it }
    }

    override suspend fun markRead(messageId: String): Unit = unused()

    override suspend fun uploadMedia(bytes: ByteArray, contentType: String, fileName: String?): MediaRef {
        uploads += bytes
        return MediaRef("media-${uploads.size}", contentType, bytes.size.toLong(), fileName)
    }

    override suspend fun downloadMedia(mediaId: String): ByteArray {
        downloads++
        return mediaId.toByteArray()
    }

    private fun unused(): Nothing = throw UnsupportedOperationException("not used by these tests")

    companion object {
        const val OWN_NUMBER = "+12025550100"

        fun networkError() = BackendException(0, BackendException.NETWORK, "offline")
    }
}

class FakeTokenStore : TokenStore {
    override val token = MutableStateFlow<String?>(null)
    override fun save(token: String) {
        this.token.value = token
    }

    override fun clear() {
        token.value = null
    }
}

class FakeSession(backend: FakeBackend) : SessionRepository {
    override val state = MutableStateFlow<SessionState>(SessionState.LoggedIn(backend.account, "line1"))
    override val selectedLine: Line? = null
    override suspend fun login(username: String, password: String) = Unit
    override suspend fun logout() = Unit
    override suspend fun refreshAccount() = Unit
    override suspend fun selectLine(lineId: String) = Unit
}

class FakeContactNames(private val names: Map<String, String> = emptyMap()) : ContactNames {
    override val version = MutableStateFlow(0)
    override suspend fun nameFor(number: String): String? = names[number]
    override fun refresh() = Unit
}

class RecordingNotifications : AppNotifications {
    data class Shown(val conversationId: String, val from: String, val name: String?, val text: String, val group: Boolean)

    val shown = mutableListOf<Shown>()
    var posts = 0
    val cancelled = mutableListOf<String>()

    override var openConversationId: String? = null
    override fun ensureChannels() = Unit
    override fun showMissedCall(number: String, displayName: String?, callId: String) = Unit
    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) {
        posts++
        shown += messages.map { Shown(conversationId, it.from, it.name, it.text, group) }
    }

    override fun cancelMessage(conversationId: String) {
        cancelled += conversationId
    }

    override fun cancelAll() = Unit
}
