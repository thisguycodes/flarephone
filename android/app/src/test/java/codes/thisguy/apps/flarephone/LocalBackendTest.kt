package codes.thisguy.apps.flarephone

import android.net.Uri
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.backend.RetrofitBackendApi
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.backendClient
import codes.thisguy.apps.flarephone.data.PhoneDatabase
import codes.thisguy.apps.flarephone.data.PlainData
import codes.thisguy.apps.flarephone.data.Vault
import codes.thisguy.apps.flarephone.data.identity
import codes.thisguy.apps.flarephone.data.phoneContext
import codes.thisguy.apps.flarephone.data.Conversation
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.History
import codes.thisguy.apps.flarephone.data.MessageRecord
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.ReadState
import codes.thisguy.apps.flarephone.data.Received
import codes.thisguy.apps.flarephone.data.RecordingNotifications
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.Sync
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.FakeCallHost
import codes.thisguy.apps.flarephone.telecom.FakeMedia
import codes.thisguy.apps.flarephone.telecom.FakeTelecom
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val NUMBER = "+12025550123"
private const val UNDELIVERABLE = "+12025550104"

/**
 * The app's own code against the real backend of `backend/`, started with `npm run dev`. LOCAL_BACKEND is its
 * address; without it Gradle leaves this class out. Only Google, Android's Telecom and the media are invented.
 */
@RunWith(RobolectricTestRunner::class)
class LocalBackendTest {
    private val server = System.getenv("LOCAL_BACKEND")!!
    private val http = OkHttpClient()
    private val phones = mutableListOf<Phone>()

    private fun get(path: String) = http.newCall(Request.Builder().url("$server/test/$path").build()).execute().use {
        check(it.isSuccessful)
        it.body.string()
    }

    @Serializable
    private class SentPush(val data: Map<String, String>)

    /** Delivers what the backend has sent to FCM, like Google would, until [done]. */
    private suspend fun until(what: String, done: suspend () -> Boolean) {
        val end = System.nanoTime() + 25_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { "Still waiting for: $what" }
            BackendJson.decodeFromString<List<SentPush>>(get("pushes")).forEach { push -> phones.forEach { it.handler.handle(push.data) } }
            delay(100)
        }
    }

    /** An installation of the app. */
    private inner class Phone {
        private val name = UUID.randomUUID().toString()
        val context = phoneContext(name)
        private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + main)
        val phone = PhoneDatabase.open(context, TestEncryption)
        val identity = identity(context).apply { installationId = name }
        private val vault = Vault(context, TestEncryption, identity, PlainData(context, phone, identity), scope) {}
        val db get() = runBlocking { vault.db() }
        val api: RetrofitBackendApi = RetrofitBackendApi.create("$server/v1/", backendClient(identity) { tokens.tokenAfter(it) })
        val tokens: TokenRenewal = TokenRenewal(identity, api)
        val notifications = RecordingNotifications()
        private val names = FakeContactNames(mapOf(NUMBER to "ThisGuy"))
        val session = DefaultSessionRepository(
            phone, vault, api, identity, scope, integrityToken = { error("not asked for") }, forgetGoogleAccount = {}, eraseAppData = {},
        )
        val queue = QueueStore(context, phone, vault, identity, notifications, names)
        val sync = Sync(context, phone, vault, api, identity, tokens, queue, upToDate = {})
        val history = History(context, phone, vault, api, identity, sync, queue, requestSync = {})
        val messages = MessageRepository(context, vault, phone, notifications, scope, requestSync = {})
        val media = mutableListOf<FakeMedia>()
        private val calls = CallManager(
            scope, api, { FakeMedia().also(media::add) }, queue::add, FakeCallHost(),
        )
        val handler = PushHandler(
            session, identity, phone, queue, names, ring = { call, name -> withContext(main) { calls.onIncomingCall(call, name) } },
            upToDate = {}, requestSync = {},
        )

        init {
            phones += this
        }

        val call get() = calls.current.value?.state?.value
        val lines get() = (session.state.value as SessionState.LoggedIn).lines

        suspend fun signIn(sub: String = "thisguy"): Boolean {
            val otherPhone = session.login(get("id-token?sub=$sub"))
            assertTrue(sync.run())
            session.state.first { (it as SessionState.LoggedIn).lines.isNotEmpty() }
            return otherPhone
        }

        suspend fun text(text: String?, to: String = NUMBER, vararg pictures: OutgoingAttachment): String {
            val known = all().map { it.id }.toSet()
            messages.send(thread(to), text, pictures.toList())
            sync.run()
            return all().single { it.id !in known && it.from != to }.id
        }

        fun thread(to: String = NUMBER) = Conversation.of(lines.first().id, listOf(to)).id
        suspend fun all() = db.messageDao().all()
        suspend fun message(id: String): MessageRecord? = db.messageDao().byIds(listOf(id)).firstOrNull()
        suspend fun reply(text: String) = all().firstOrNull { it.from == NUMBER && it.text == text }

        /** What Android's Telecom does: it accepts the call. */
        suspend fun onCall(action: CallManager.() -> Unit) = withContext(main) { calls.action() }

        suspend fun place(to: String = NUMBER) = onCall {
            placeCall(lines.first().id, to, null)
            active!!.attachTelecom(FakeTelecom())
        }

        fun close() {
            scope.cancel()
            db.close()
            phone.close()
            main.close()
        }
    }

    @After
    fun tearDown() = phones.forEach { it.close() }

    private suspend fun signedIn(sub: String = "thisguy") = Phone().also { it.signIn(sub) }

    private suspend fun expectRefusal(status: Int, code: String, request: suspend () -> Unit) {
        val refusal = runCatching { request() }.exceptionOrNull() as? BackendException
        assertEquals(status to code, refusal?.httpStatus to refusal?.code)
    }

    @Test
    fun `sign-in brings the lines, and strangers are refused`() = runBlocking {
        val phone = signedIn()
        assertEquals(Line("line-1", "+12025550100", "US", "Personal"), phone.lines.first())

        val stranger = Phone()
        expectRefusal(403, BackendException.NOT_ALLOWED) { stranger.signIn("stranger") }
        assertEquals(SessionState.LoggedOut, stranger.session.state.value)
    }

    @Test
    fun `texts, their status, replies and read marks reach every phone`() = runBlocking {
        val phone = signedIn()
        val other = signedIn()
        val id = phone.text("Hello")
        assertEquals("+12025550100", phone.message(id)!!.from)
        assertEquals(MessageStatus.SENT, phone.message(id)!!.status)
        until("the reply") { phones.all { it.message(id)?.status == MessageStatus.DELIVERED && it.reply("You said: \"Hello\"") != null } }
        assertEquals("ThisGuy", phone.notifications.shown.single().name)

        val reply = phone.reply("You said: \"Hello\"")!!.id
        assertEquals(ReadState.UNREAD, other.message(reply)!!.read)
        phone.messages.markRead(phone.thread())
        assertTrue(phone.sync.run())
        assertEquals(ReadState.READ, phone.message(reply)!!.read)
        until("the read mark") { other.message(reply)!!.read == ReadState.READ }
        assertEquals(emptyList<Notice>(), phones.flatMap { it.notifications.notices })
    }

    @Test
    fun `a text that fails can be sent again, and a picture is refused for good`() = runBlocking {
        val phone = signedIn()
        val id = phone.text("Hello", UNDELIVERABLE)
        until("the failure") { phone.message(id)!!.status == MessageStatus.FAILED }
        phone.messages.retry(id)
        assertTrue(phone.sync.run())
        until("the second failure") { phone.message(id)!!.run { attempt == 2 && status == MessageStatus.FAILED } }

        // Larger than what the backend reads of any request.
        val picture = File.createTempFile("picture", ".jpg").apply { writeBytes(ByteArray(3_000_000)) }
        val refused = phone.text(null, NUMBER, OutgoingAttachment(Uri.fromFile(picture), "image/jpeg", "picture.jpg"))
        // The backend refuses it without reading it all. If the connection ends first, the app does not see the answer and tries again.
        until("the refusal") { phone.sync.run() && phone.message(refused)!!.status == MessageStatus.FAILED }
        expectRefusal(404, "not_found") { phone.api.downloadFile(1, 0, ByteArrayOutputStream()) }
    }

    @Test
    fun `what is stored is deleted at the backend, and a sign-in tells of other phones until they sign out`() = runBlocking {
        // The backend keeps its data from one run to the next.
        val user = UUID.randomUUID().toString()
        val first = Phone()
        assertFalse(first.signIn(user))
        first.text("Hello")
        until("the reply") { first.reply("You said: \"Hello\"") != null }
        assertTrue(first.sync.run())
        val state = first.phone.stateDao().get()!!
        assertEquals(state.last, state.confirmed)
        assertEquals(emptyList<QueueEntry>(), first.api.readQueue(QueueRequest(state.last, first.identity.publicKey, null)).entries)

        val second = Phone()
        assertTrue(second.signIn(user))
        first.api.logout()
        second.api.logout()
        assertFalse(Phone().signIn(user))
    }

    @Test
    fun `a locked phone gets everything but the texts, and those once it is unlocked`() = runBlocking {
        val user = UUID.randomUUID().toString()
        val phone = signedIn(user)
        val id = phone.text("Hello")
        setLocked(true)
        until("the reply") { phone.notifications.shown.isNotEmpty() }
        assertEquals("ThisGuy" to null, phone.notifications.shown.single().let { it.name to it.text })
        assertEquals(listOf(id), phone.all().map { it.id })
        assertTrue(phone.sync.run())
        val state = phone.phone.stateDao().get()!!
        assertEquals(state.last, state.confirmed)
        setLocked(false)
        phone.queue.settle()
        assertEquals(MessageStatus.DELIVERED, phone.message(id)!!.status)
        assertEquals(ReadState.UNREAD, phone.reply("You said: \"Hello\"")!!.read)
    }

    @Test
    fun `a new phone gets the history from the other one`() = runBlocking {
        val old = signedIn("history")
        old.text("Hello")
        until("the reply") { old.reply("You said: \"Hello\"") != null }

        val new = signedIn("history")
        assertEquals(0, new.all().size)
        val code = new.history.newCode()!!
        val file = old.history.write(PairingCode.parse(PairingCode.ADDRESS + code.digits)!!) {}!!
        assertEquals(Received.ALL, new.history.read(code, Uri.fromFile(file)) {})
        assertTrue(new.sync.run())
        assertEquals(old.all(), new.all())
        assertEquals(2, new.all().size)

        // A phone of somebody else, and one that has signed out.
        assertNull(signedIn("nobody").history.write(code) {})
        new.api.logout()
        assertNull(old.history.write(code) {})
    }

    @Test
    fun `a token is replaced, a copy of an old one ends the sign-in, and so does signing out`() = runBlocking {
        val phone = signedIn()
        val first = phone.identity.token.value!!
        phone.tokens.renew()
        assertNotEquals(first, phone.identity.token.value)
        assertTrue(phone.sync.run())
        assertNotEquals(null, phone.identity.token.value)

        // Signing in again ends the token that is in use elsewhere. The renewal after the 401 is refused as well.
        val copy = identity(phone.context)
        val tokens = arrayOfNulls<TokenRenewal>(1)
        val api = RetrofitBackendApi.create("$server/v1/", backendClient(copy) { tokens[0]!!.tokenAfter(it) })
        tokens[0] = TokenRenewal(copy, api)
        phone.signIn()
        expectRefusal(401, BackendException.UNAUTHORIZED) { api.readQueue(QueueRequest(0, copy.publicKey, null)) }
        assertNull(copy.token.value)

        assertTrue(phone.sync.run())
        phone.api.logout()
        expectRefusal(401, BackendException.UNAUTHORIZED) { phone.api.readQueue(QueueRequest(0, phone.identity.publicKey, null)) }
        withTimeout(5_000) { phone.session.state.first { it is SessionState.LoggedIn && it.signInAgain } }
        Unit
    }

    @Test
    fun `an outgoing call connects, takes no keypad tones, and its end reaches every phone`() = runBlocking {
        // Of its own user: a line has one call at a time.
        val phone = signedIn("somebody")
        val other = signedIn("somebody")
        phone.place()
        until("the answer") { phone.call?.phase == CallPhase.ACTIVE && phone.media.single().log.size == 3 }
        val (offer, answer, remote) = phone.media.single().log
        assertEquals("createPublishOffer", offer)
        assertTrue(answer, answer.startsWith("setPublishAnswer:answer for "))
        assertTrue(remote, remote.startsWith("acceptRemoteOffer:offer of "))
        val id = phone.call!!.callId

        phone.onCall { active!!.sendDtmf("5") }
        until("the refusal of the tone") { !phone.call!!.dtmfSupported }
        assertEquals(CallPhase.ACTIVE, phone.call!!.phase)
        phone.onCall { active!!.hangup() }
        until("the end") { phones.all { it.db.callDao().byId(id)?.endReason != null } }
        for (each in phones) each.db.callDao().byId(id)!!.run {
            assertEquals(CallDirection.OUTBOUND to NUMBER, direction to remoteNumber)
            assertEquals(CallEndReason.LOCAL_HANGUP, endReason)
            assertNotEquals(null, answeredAt)
        }
        assertNull(other.call)
    }

    @Test
    fun `an incoming call rings everywhere, is answered once, and the caller may give up`() = runBlocking {
        val phone = signedIn("somebody")
        val other = signedIn("somebody")
        phone.text("call me")
        until("the call") { phones.all { it.call?.phase == CallPhase.RINGING } }
        val id = phone.call!!.callId
        assertEquals(NUMBER to "ThisGuy", phone.call!!.run { remoteNumber to displayName })

        phone.onCall {
            active!!.attachTelecom(FakeTelecom())
            assertTrue(answer(id))
        }
        until("the connection") { phone.media.singleOrNull()?.log?.size == 3 && phone.call?.phase == CallPhase.ACTIVE }
        until("the end on the other phone") { other.call?.endReason == CallEndReason.ANSWERED_ELSEWHERE }
        phone.onCall { active!!.hangup() }
        until("the end") { phones.all { it.db.callDao().byId(id)?.endReason == CallEndReason.LOCAL_HANGUP } }
        assertEquals(emptyList<Any>(), phones.flatMap { it.notifications.missed })

        // Declined on one phone, it stops ringing on the other.
        phone.text("Call me")
        until("the second call") { phones.all { it.call?.phase == CallPhase.RINGING } }
        phone.onCall { active!!.hangup() }
        until("the end on both") { phones.all { it.call?.endReason == CallEndReason.DECLINED } }
        assertEquals(emptyList<Any>(), phones.flatMap { it.notifications.missed })
    }
}
