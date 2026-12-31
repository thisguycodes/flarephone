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
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.MediaAnswerResponse
import codes.thisguy.apps.flarephone.backend.MediaOfferRequest
import codes.thisguy.apps.flarephone.backend.MessageFile
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.RenegotiateRequest
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Scriptable in-memory [BackendApi] for the tests of this package. Call-control endpoints are unused. */
class FakeBackend : BackendApi {
    var account = Account(
        userId = "u1",
        displayName = "Test User",
        lines = listOf(
            Line("line1", OWN_NUMBER, "US", "Main"),
            Line("line2", "+12025550199", "US", "Second"),
        ),
    )
    var accountError: BackendException? = null
    val logins = mutableListOf<LoginRequest>()
    var logouts = 0
    var onLogout: () -> Unit = {}

    /** Pages of GET /changes by cursor (null = first page). */
    val changes = mutableMapOf<String?, ChangesPage>()
    val changeRequests = mutableListOf<String?>()
    var onGetChanges: suspend () -> Unit = {}

    /** Errors thrown by the next sendMessage calls, one per call. */
    val sendErrors = ArrayDeque<BackendException>()
    val sendCalls = mutableListOf<Pair<String, SendMessageRequest>>()

    /** Name and content of the files of each sendMessage call. */
    val sentFiles = mutableListOf<List<Pair<String?, String>>>()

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

    override suspend fun registerDevice(installationId: String) = Unit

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
        return changes[since] ?: ChangesPage(cursor = since ?: "empty", hasMore = false)
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>) {
        sendCalls += messageId to request
        sentFiles += files.map { it.fileName to it.file.readText() }
        sendErrors.removeFirstOrNull()?.let { throw it }
    }

    override fun mediaUrl(mediaId: String) = "https://backend.example/media/$mediaId"

    private fun unused(): Nothing = throw UnsupportedOperationException("not used by these tests")

    companion object {
        const val OWN_NUMBER = "+12025550100"

        fun networkError() = BackendException(0, BackendException.NETWORK, "offline")
    }
}

class FakeSession(account: Account = FakeBackend().account) : SessionRepository {
    override val state = MutableStateFlow<SessionState>(SessionState.LoggedIn(account, null))
    var refreshes = 0
    override suspend fun login(username: String, password: String) = Unit
    override suspend fun logout() = Unit
    override suspend fun refreshAccount() {
        refreshes++
    }
    override fun selectLine(lineId: String) = Unit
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
}
