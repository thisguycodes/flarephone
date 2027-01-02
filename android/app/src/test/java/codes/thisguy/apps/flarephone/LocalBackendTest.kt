package codes.thisguy.apps.flarephone

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.backend.RetrofitBackendApi
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.backendClient
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.Backup
import codes.thisguy.apps.flarephone.data.Conversation
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.FakeDrive
import codes.thisguy.apps.flarephone.data.FakePasskeyProvider
import codes.thisguy.apps.flarephone.data.MessageRecord
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.ReadState
import codes.thisguy.apps.flarephone.data.RecordingNotifications
import codes.thisguy.apps.flarephone.data.Restore
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.Sync
import codes.thisguy.apps.flarephone.data.newKey
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.FakeCallHost
import codes.thisguy.apps.flarephone.telecom.FakeMedia
import codes.thisguy.apps.flarephone.telecom.FakeTelecom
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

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

    /** An installation of the app. Those of one user share [drive] and [key]. */
    private inner class Phone(val drive: FakeDrive = FakeDrive(), val key: ByteArray = newKey(), registers: Boolean = true) {
        private val name = UUID.randomUUID().toString()
        private val context: Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = File(super.getFilesDir(), name).apply { mkdirs() }
        }
        private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + main)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val identityFile = File(context.filesDir, "identity.json")
        val identity = Identity(identityFile).apply { if (registers) installationId = name }
        val api: RetrofitBackendApi = RetrofitBackendApi.create("$server/v1/", backendClient(identity) { tokens.tokenAfter(it) })
        val tokens: TokenRenewal = TokenRenewal(identity, api)
        val notifications = RecordingNotifications()
        private val names = FakeContactNames(mapOf(NUMBER to "ThisGuy"))
        val session = DefaultSessionRepository(
            db, api, identity, scope, drive, integrityToken = { error("not asked for") }, forgetGoogleAccount = {}, eraseAppData = {},
        )
        val queue = QueueStore(db, identity, notifications, names)
        val sync = Sync(context, db, api, identity, tokens, queue, upToDate = {})
        val messages = MessageRepository(context, db, notifications, scope, requestSync = {})
        val backup = Backup(context, db, identity, api, drive)
        val restore = Restore(context, db, identity, api, drive, backup, notifications, requestSync = {})
        val media = mutableListOf<FakeMedia>()
        private val calls = CallManager(
            scope, api, { FakeMedia().also(media::add) }, db.callDao(), notifications, FakeCallHost(),
        )
        val handler = PushHandler(
            session, identity, db, queue, names, ring = { call, name -> withContext(main) { calls.onIncomingCall(call, name) } },
            upToDate = {}, requestSync = {},
        )

        init {
            phones += this
            identity.backupKey = key
            FakePasskeyProvider().protect(key, drive)
        }

        val call get() = calls.current.value?.state?.value
        val lines get() = (session.state.value as SessionState.LoggedIn).lines

        suspend fun signIn(sub: String = "thisguy") {
            session.login(get("id-token?sub=$sub")) { error("Drive is allowed") }
            assertTrue(sync.run())
            session.state.first { (it as SessionState.LoggedIn).lines.isNotEmpty() }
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
            main.close()
        }
    }

    @After
    fun tearDown() = phones.forEach { it.close() }

    private suspend fun signedIn(sub: String = "thisguy", drive: FakeDrive = FakeDrive(), key: ByteArray = newKey()) =
        Phone(drive, key).also { it.signIn(sub) }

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
        assertEquals(phone.db.stateDao().get()!!.last, phone.api.readQueue(QueueRequest(0, phone.identity.publicKey)).entries.last().number)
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
        expectRefusal(404, "not_found") { phone.api.downloadFile(1, 0) }
    }

    @Test
    fun `the backup confirms the queue, and a new phone takes over the rest`() = runBlocking {
        val old = signedIn()
        assertTrue(old.restore.run())
        val id = old.text("In the backup")
        until("the reply") { old.reply("You said: \"In the backup\"") != null }
        assertEquals(Backup.Result.COMPLETE, old.backup.run())
        // Only a new `lines` entry.
        assertEquals(1, old.api.readQueue(QueueRequest(0, old.identity.publicKey)).entries.size)
        val state = old.db.stateDao().get()!!
        assertEquals(state.last, state.confirmed)
        val later = old.text("After the backup")
        until("the second reply") { old.reply("You said: \"After the backup\"") != null }

        val new = signedIn(drive = old.drive, key = old.key)
        assertNull(new.message(later))
        assertTrue(new.restore.run())
        assertTrue(new.sync.run())
        assertEquals(old.all().map { it.id to it.text }, new.all().map { it.id to it.text })
        assertTrue(new.all().map { it.id }.containsAll(listOf(id, later)))
        assertEquals(emptyList<Notice>(), new.notifications.notices)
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
        val copy = Identity(phone.identityFile)
        val tokens = arrayOfNulls<TokenRenewal>(1)
        val api = RetrofitBackendApi.create("$server/v1/", backendClient(copy) { tokens[0]!!.tokenAfter(it) })
        tokens[0] = TokenRenewal(copy, api)
        phone.signIn()
        expectRefusal(401, BackendException.UNAUTHORIZED) { api.readQueue(QueueRequest(0, copy.publicKey)) }
        assertNull(copy.token.value)

        assertTrue(phone.sync.run())
        phone.api.logout()
        expectRefusal(401, BackendException.UNAUTHORIZED) { phone.api.readQueue(QueueRequest(0, phone.identity.publicKey)) }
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
        until("the end") { phones.all { it.db.callDao().hasEnded(id) } }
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
