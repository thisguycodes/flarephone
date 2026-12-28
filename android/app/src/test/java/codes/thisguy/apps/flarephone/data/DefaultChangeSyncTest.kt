package codes.thisguy.apps.flarephone.data

import android.app.Application
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.CallState
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.Conversation
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DefaultChangeSyncTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val backend = FakeBackend()
    private val session = FakeSession(backend)
    private val notifications = RecordingNotifications()
    private val sync = DefaultChangeSync(db, backend, session, notifications, FakeContactNames(mapOf(REMOTE to "Ada")))

    @After
    fun tearDown() = db.close()

    private fun page(
        vararg messages: Message, unread: Int = 1, cursor: String = "1", hasMore: Boolean = false,
    ) = ChangesPage(messages.toList(), listOf(thread(unread)), cursor = cursor, hasMore = hasMore)

    private fun thread(unread: Int) = Conversation(THREAD, "line1", listOf(REMOTE), unread)

    private fun inbound(id: String, text: String? = id, media: List<MediaRef> = emptyList(), sentAt: Long = 10) = Message(
        id, THREAD, MessageDirection.INBOUND, REMOTE, listOf(FakeBackend.OWN_NUMBER), text, media, MessageStatus.RECEIVED,
        sentAt = sentAt,
    )

    private suspend fun stored() = db.messageDao().observeConversation(THREAD).first().map { it.message.id }

    /** The state after a first sync that brought [messages]. */
    private suspend fun synced(vararg messages: Message) {
        backend.changes[null] = page(*messages, unread = 0, cursor = "start")
        sync.sync()
        notifications.cancelled.clear()
    }

    @Test
    fun `the first sync reads every page and announces nothing`() = runBlocking {
        backend.changes[null] = page(inbound("m1"), cursor = "1", hasMore = true)
        backend.changes["1"] = page(inbound("m2"), cursor = "2")

        sync.sync()

        assertEquals(listOf(null, "1"), backend.changeRequests)
        assertEquals(listOf("m1", "m2"), stored())
        assertEquals("2", db.syncStateDao().cursor())
        assertTrue(notifications.shown.isEmpty())
    }

    @Test
    fun `a new inbound message is announced once, with the contact name`() = runBlocking {
        synced(inbound("old"))
        val photo = inbound("m1", text = null, media = listOf(MediaRef("media-1", "image/png")))
        backend.changes["start"] = page(inbound("old"), photo, cursor = "2")
        // The same message again, after a change the app does not care about.
        backend.changes["2"] = page(photo, cursor = "3")

        sync.sync()
        sync.sync()

        assertEquals(
            listOf(RecordingNotifications.Shown(THREAD, REMOTE, "Ada", "Photo", group = false)),
            notifications.shown,
        )
        assertTrue(notifications.cancelled.isEmpty())
    }

    @Test
    fun `messages read on another device and own messages are not announced`() = runBlocking {
        synced()
        val own = inbound("m2").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.SENT)
        backend.changes["start"] = page(inbound("m1"), unread = 0, cursor = "2", hasMore = true)
        backend.changes["2"] = page(own, unread = 1, cursor = "3")

        sync.sync()

        assertTrue(notifications.shown.isEmpty())
        assertEquals(listOf(THREAD), notifications.cancelled)
    }

    @Test
    fun `a burst is announced in one go, oldest first`() = runBlocking {
        synced()
        backend.changes["start"] = page(*(9L downTo 1L).map { inbound("m$it", sentAt = it) }.toTypedArray(), cursor = "2")

        sync.sync()

        assertEquals((1..9).map { "m$it" }, notifications.shown.map { it.text })
        assertEquals(1, notifications.posts)
    }

    @Test
    fun `group messages are announced as such`() = runBlocking {
        synced()
        val group = Conversation("line1:$REMOTE,+12025550142", "line1", listOf("+12025550142", REMOTE), 1)
        backend.changes["start"] =
            ChangesPage(listOf(inbound("m1").copy(conversationId = group.id)), listOf(group), cursor = "2", hasMore = false)

        sync.sync()

        assertTrue(notifications.shown.single().group)
        // Stored in key order, whatever order the backend uses.
        assertEquals("$REMOTE,+12025550142", db.conversationDao().byId(group.id)?.participants)
    }

    @Test
    fun `the feed wins over the local row and keeps downloaded files`() = runBlocking {
        val message = inbound("m1", media = listOf(MediaRef("media-1", "image/png"), MediaRef("media-2", "image/png")))
            .copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.QUEUED)
        synced(message)
        db.messageDao().setAttachmentPath("media-2", "/files/2.png")
        db.messageDao().setStatus("m1", MessageStatus.FAILED, "network")
        backend.changes["start"] = page(message.copy(status = MessageStatus.DELIVERED), cursor = "2")

        sync.sync()

        val row = db.messageDao().withAttachments("m1")!!
        assertEquals(MessageStatus.DELIVERED, row.message.status)
        assertNull(row.message.errorCode)
        assertEquals(listOf(null, "/files/2.png"), row.attachments.sortedBy { it.position }.map { it.localPath })
    }

    @Test
    fun `deleted messages go, also their attachments`() = runBlocking {
        synced(inbound("m1", media = listOf(MediaRef("media-1", "image/png"))), inbound("m2"))
        backend.changes["start"] = ChangesPage(deletedMessageIds = listOf("m1", "never seen"), cursor = "2", hasMore = false)

        sync.sync()

        assertEquals(listOf("m2"), stored())
        assertNull(db.messageDao().attachmentByMediaId("media-1"))
    }

    @Test
    fun `calls are added to the history without losing the telecom id`() = runBlocking {
        val log = DefaultCallLogRepository(db)
        log.upsert(
            CallRecord("c1", "telecom-1", "line1", CallDirection.INBOUND, REMOTE, "Local Name", 100, null, null, null),
        )
        fun call(id: String, direction: CallDirection) = CallInfo(
            id, direction, "line1", from = "from", to = "to", state = CallState.ENDED,
            endReason = CallEndReason.REMOTE_HANGUP, startedAt = 100, answeredAt = 110, endedAt = 160,
        )
        backend.changes[null] = ChangesPage(
            calls = listOf(call("c1", CallDirection.INBOUND), call("c2", CallDirection.OUTBOUND)), cursor = "1", hasMore = false,
        )

        sync.sync()

        val calls = log.calls.first().associateBy { it.callId }
        assertEquals(setOf("c1", "c2"), calls.keys)
        assertEquals("telecom-1", calls.getValue("c1").telecomId)
        assertEquals(110L, calls.getValue("c1").answeredAt)
        assertEquals("from", calls.getValue("c1").remoteNumber)
        assertEquals("to", calls.getValue("c2").remoteNumber)
    }

    @Test
    fun `an expired cursor starts again and keeps the rows`() = runBlocking {
        synced(inbound("m1"))
        backend.expiredCursors += "start"
        backend.changes[null] = page(inbound("m1"), inbound("m2"), cursor = "9")

        sync.sync()

        assertEquals(listOf(null, "start", null), backend.changeRequests)
        assertEquals(listOf("m1", "m2"), stored())
        assertEquals("9", db.syncStateDao().cursor())
        assertEquals(listOf("m2"), notifications.shown.map { it.text })
    }

    @Test
    fun `a failure keeps the pages applied so far`() = runBlocking {
        backend.changes[null] = page(inbound("m1"), cursor = "1", hasMore = true)
        backend.onGetChanges = { if (backend.changeRequests.last() == "1") throw FakeBackend.networkError() }

        try {
            sync.sync()
            fail("expected BackendException")
        } catch (e: BackendException) {
            assertEquals(BackendException.NETWORK, e.code)
        }

        assertEquals(listOf("m1"), stored())
        assertEquals("1", db.syncStateDao().cursor())
    }

    @Test
    fun `what arrives after the user signed out is dropped`() = runBlocking {
        backend.changes[null] = page(inbound("m1"), hasMore = true)
        val signedIn = session.state.value
        val other = SessionState.LoggedIn(backend.account.copy(userId = "u2"), "line1")
        for (next in listOf(SessionState.LoggedOut, other)) {
            session.state.value = signedIn
            backend.changeRequests.clear()
            backend.onGetChanges = { session.state.value = next }

            sync.sync()

            assertEquals(1, backend.changeRequests.size)
            assertTrue(stored().isEmpty())
            assertNull(db.syncStateDao().cursor())
        }
    }

    @Test
    fun `signed out, nothing is requested`() = runBlocking {
        session.state.value = SessionState.LoggedOut
        sync.sync()
        assertTrue(backend.changeRequests.isEmpty())
    }

    @Test
    fun `concurrent syncs run one after the other`() = runBlocking {
        backend.changes[null] = page(inbound("m1"), cursor = "1")
        var running = 0
        backend.onGetChanges = {
            assertEquals(1, ++running)
            delay(50)
            running--
        }

        List(2) { launch(Dispatchers.Default) { sync.sync() } }.joinAll()

        assertEquals(listOf(null, "1"), backend.changeRequests)
    }

    private companion object {
        const val REMOTE = "+12025550123"
        const val THREAD = "line1:$REMOTE"
    }
}
