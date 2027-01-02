package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.ConfirmReply
import codes.thisguy.apps.flarephone.backend.ConfirmRequest
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.HangupRequest
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.MessageContent
import codes.thisguy.apps.flarephone.backend.MessageFile
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.QueuePage
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.backend.ReadRequest
import codes.thisguy.apps.flarephone.backend.Receipt
import codes.thisguy.apps.flarephone.backend.RenewRequest
import codes.thisguy.apps.flarephone.backend.SdpAnswer
import codes.thisguy.apps.flarephone.backend.SdpOffer
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals

/**
 * Scriptable backend with the queue of one device, whose public keys are [key] and [contentKey]. Without the second it is a
 * backend that does not know it yet. Call-control endpoints are unused.
 */
class FakeBackend(private val key: () -> String = { error("no key") }, private val contentKey: () -> String? = { null }) : BackendApi {
    /** What waits for the device, oldest first. */
    val entries = mutableListOf<QueueEntry>()
    var last = 0L
    var pageSize = 200
    var renewDue = false
    val reads = mutableListOf<QueueRequest>()

    /** Runs after the reply to readQueue has been put together. */
    var onRead: suspend () -> Unit = {}

    val files = mutableMapOf<Pair<Long, Int>, ByteArray>()
    var downloadError: BackendException? = null

    val renewals = mutableListOf<String>()
    var renewError: BackendException? = null

    val logins = mutableListOf<LoginRequest>()
    var otherDevices = false
    /** Errors thrown by the next logins, one per login. */
    val loginErrors = ArrayDeque<BackendException>()
    var logouts = 0
    var onLogout: () -> Unit = {}

    /** Errors thrown by the next sendMessage calls, one per call. */
    val sendErrors = ArrayDeque<BackendException>()
    var onSend: suspend () -> Unit = {}
    val sendCalls = mutableListOf<Pair<String, SendMessageRequest>>()

    /** Name and content of the files of each sendMessage call. */
    val sentFiles = mutableListOf<List<Pair<String?, String>>>()

    /** Whether the replies bring an entry. */
    var receipts = true
    val readMarks = mutableListOf<List<String>>()
    var readMarkError: BackendException? = null

    val confirmed = mutableListOf<ConfirmRequest>()
    var onConfirm: suspend () -> Unit = {}

    /** For the next confirmation. */
    var rotateDue = false

    /** A new entry in the queue; the caller may push it. The text and the files of a message come apart from it. */
    fun put(item: QueueItem, publicKey: String = key(), contentKey: String? = contentKey()): QueueEntry {
        val number = maxOf(last, 1_000_000_000_000) + 1
        if (item !is QueueItem.NewMessage || contentKey == null) return append(Sealing.keyId(publicKey), seal(publicKey, item, Sealing.ENTRY))
        val content = MessageContent(item.message.text, List(item.message.files) { Attachment("image/png", "$it.png", fileKey(number, it)) })
        val envelope: QueueItem = item.copy(message = item.message.copy(text = null))
        return append(
            Sealing.keyId(publicKey), seal(publicKey, envelope, Sealing.ENTRY), Sealing.keyId(contentKey), seal(contentKey, content, Sealing.CONTENT, item.message.id),
        )
    }

    private inline fun <reified T> seal(publicKey: String, value: T, purpose: String, aad: String = ""): String =
        Base64.getEncoder().encodeToString(Sealing.seal(publicKey, BackendJson.encodeToString(value).toByteArray(), purpose, aad))

    fun append(keyId: String, payload: String, contentKeyId: String? = null, content: String? = null): QueueEntry {
        val entry = QueueEntry(number = maxOf(last, 1_000_000_000_000) + 1, previous = last, keyId, payload, contentKeyId, content)
        last = entry.number
        entries += entry
        return entry
    }

    /** Every entry has its own. */
    private fun fileKey(entry: Long, position: Int): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest("$entry/$position".toByteArray()))

    fun putFile(entry: QueueEntry, position: Int, content: String) {
        val out = ByteArrayOutputStream()
        EncryptingStream(out, Base64.getDecoder().decode(fileKey(entry.number, position))).run {
            write(content.toByteArray())
            finish()
        }
        files[entry.number to position] = out.toByteArray()
    }

    override suspend fun login(request: LoginRequest): LoginResponse {
        logins += request
        loginErrors.removeFirstOrNull()?.let { throw it }
        return LoginResponse("person.1.first", otherDevices)
    }

    override suspend fun renewToken(request: RenewRequest) {
        renewals += request.nextToken
        renewError?.let { throw it }
    }

    override suspend fun logout() {
        logouts++
        onLogout()
    }

    /** Of the user's other phones. */
    val otherKeys = mutableListOf<String>()

    override suspend fun publicKeys(): List<String> = otherKeys

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): SdpAnswer = unused()
    override suspend fun answerCall(callId: String, offer: SdpOffer): SdpAnswer = unused()
    override suspend fun answerMedia(callId: String, answer: SdpAnswer): Unit = unused()
    override suspend fun hangupCall(callId: String, request: HangupRequest): Unit = unused()
    override suspend fun sendDtmf(callId: String, request: DtmfRequest): Unit = unused()
    override fun callEvents(callId: String): Flow<CallEvent> = emptyFlow()

    override suspend fun readQueue(request: QueueRequest): QueuePage {
        reads += request
        val waiting = entries.filter { it.number > request.after }
        val page = QueuePage(waiting.take(pageSize), more = waiting.size > pageSize, renew = renewDue)
        onRead()
        return page
    }

    override suspend fun downloadFile(number: Long, position: Int, to: OutputStream) {
        // It breaks off in the middle.
        downloadError?.let { to.write(1); throw it }
        to.write(files[number to position] ?: throw BackendException(404, "not_found", "no such file"))
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>): Receipt {
        sendCalls += messageId to request
        sentFiles += files.map { it.fileName to it.text() }
        onSend()
        sendErrors.removeFirstOrNull()?.let { throw it }
        if (!receipts) return Receipt()
        return Receipt(put(QueueItem.NewMessage(sent(messageId, request, files.size))))
    }

    override suspend fun markRead(request: ReadRequest): Receipt {
        readMarkError?.let { throw it }
        readMarks += request.messageIds
        return if (receipts) Receipt(put(QueueItem.Read(request.messageIds))) else Receipt()
    }

    override suspend fun confirmQueue(request: ConfirmRequest): ConfirmReply {
        onConfirm()
        confirmed += request
        entries.removeAll { it.number <= request.number }
        files.keys.removeAll { it.first <= request.number }
        return ConfirmReply(rotateDue.also { rotateDue = false })
    }

    private fun MessageFile.text() = open().use { it.readBytes() }.also { assertEquals(it.size.toLong(), length) }.decodeToString()

    private fun unused(): Nothing = throw UnsupportedOperationException("not used by these tests")

    companion object {
        val LINES = listOf(Line("line1", OWN_NUMBER, "US", "Main"), Line("line2", "+12025550199", "US", "Second"))
        const val OWN_NUMBER = "+12025550100"
        const val SENT_AT = 9_000_000L

        fun networkError() = BackendException(0, BackendException.NETWORK, "offline")
        fun unauthorized() = BackendException(401, BackendException.UNAUTHORIZED, "refused")
    }
}

class FakeSession(lines: List<Line> = FakeBackend.LINES) : SessionRepository {
    val loggedIn = SessionState.LoggedIn(Account("thisguy@example.com", "ThisGuy"), lines, null, signInAgain = false)
    override val state = MutableStateFlow<SessionState>(loggedIn)
    var onLogin: suspend () -> Boolean = { false }
    override suspend fun login(idToken: String) = onLogin()
    override suspend fun logout() = Unit
    override fun selectLine(lineId: String) = Unit
    override fun setAlwaysFlarephone(always: Boolean) = Unit
}

class FakeContactNames(private val names: Map<String, String> = emptyMap()) : ContactNames {
    override val version = MutableStateFlow(0)
    override suspend fun nameFor(number: String): String? = names[number]
    override fun refresh() = Unit
}

class RecordingNotifications : AppNotifications {
    data class Shown(val conversationId: String, val from: String, val name: String?, val text: String?, val group: Boolean)

    /** [Shown.text] is null if the phone was locked. */
    val shown = mutableListOf<Shown>()

    /** The texts that came later. */
    val filledIn = mutableListOf<String?>()

    /** The newest message of each notification that is there. */
    private val newest = mutableMapOf<String, String>()
    var posts = 0
    val cancelled = mutableListOf<String>()
    val notices = mutableListOf<Notice>()

    /** Call id and contact name. */
    val missed = mutableListOf<Pair<String, String?>>()

    override var openConversationId: String? = null
    override fun ensureChannels() = Unit
    override fun showMissedCall(call: CallRecord, name: String?) {
        missed += call.callId to name
    }
    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) {
        posts++
        val (announced, new) = messages.partition { it.announced }
        filledIn += announced.map { it.text }
        shown += new.map { Shown(conversationId, it.from, it.name, it.text, group) }
        new.lastOrNull()?.let { newest[conversationId] = it.id }
    }

    override fun cancelMessage(conversationId: String) {
        cancelled += conversationId
        newest -= conversationId
    }

    override fun cancelRead(ids: List<String>) = newest.filterValues { it in ids }.keys.toList().forEach(::cancelMessage)

    override fun showNotice(notice: Notice, time: Long) {
        notices += notice
    }

    override fun cancelNotice(notice: Notice) {
        notices.removeAll { it == notice }
    }
}
