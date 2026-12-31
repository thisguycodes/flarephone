package codes.thisguy.apps.flarephone.data

import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ChangeSyncTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val backend = FakeBackend()
    private val session = FakeSession()
    private val notifications = RecordingNotifications()
    private val sync =
        ChangeSync(db, backend, session, notifications, FakeContactNames(mapOf(REMOTE to "Ada")), onComplete = {})

    @After
    fun tearDown() = db.close()

    private fun page(vararg messages: Message, cursor: String = "1", hasMore: Boolean = false) =
        ChangesPage(messages.toList(), cursor = cursor, hasMore = hasMore)

    private fun inbound(id: String, text: String? = id, media: List<MediaRef> = emptyList(), sentAt: Long = 10) =
        Message(id, "line1", MessageDirection.INBOUND, REMOTE, listOf(REMOTE), text, media, MessageStatus.RECEIVED, sentAt)

    private suspend fun stored() = db.messageDao().observeConversation(THREAD).first()

    /** The state after a first sync that brought [messages]. */
    private suspend fun synced(vararg messages: Message) {
        backend.changes[null] = page(*messages, cursor = "start")
        sync.sync()
    }

    @Test
    fun `the first sync reads every page, as read, and announces nothing, also when it was interrupted`() = runBlocking {
        backend.changes[null] = page(inbound("m1"), cursor = "1", hasMore = true)
        backend.changes["1"] = page(inbound("m2"), cursor = "2")
        backend.onGetChanges = { if (backend.changeRequests.last() == "1") throw FakeBackend.networkError() }
        try {
            sync.sync()
            fail("expected BackendException")
        } catch (e: BackendException) {
            assertEquals(BackendException.NETWORK, e.code)
        }
        // What was applied stays.
        assertEquals(listOf("m1"), stored().map { it.id })

        backend.onGetChanges = {}
        sync.sync()

        assertEquals(listOf(null, "1", "1"), backend.changeRequests)
        assertEquals(listOf("m1", "m2"), stored().map { it.id })
        assertTrue(stored().none { it.unread })
        assertTrue(notifications.shown.isEmpty())
    }

    @Test
    fun `every sync reads the account`() = runBlocking {
        sync.sync()
        assertEquals(1, session.refreshes)
    }

    @Test
    fun `a new inbound message is unread and announced once, with the contact name`() = runBlocking {
        synced(inbound("old"))
        val photo = inbound("m1", text = null, media = listOf(MediaRef("media-1", "image/png")))
        backend.changes["start"] = page(inbound("old"), photo, cursor = "2")
        // The same message again, after it was read here.
        backend.changes["2"] = page(photo, cursor = "3")

        sync.sync()
        assertEquals(listOf("m1"), stored().filter { it.unread }.map { it.id })
        db.messageDao().markRead(THREAD)
        sync.sync()

        assertEquals(
            listOf(RecordingNotifications.Shown(THREAD, REMOTE, "Ada", "Photo", group = false)),
            notifications.shown,
        )
        assertTrue(stored().none { it.unread })
    }

    @Test
    fun `own messages are neither unread nor announced`() = runBlocking {
        synced()
        val own = inbound("m1").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.SENT)
        backend.changes["start"] = page(own, cursor = "2")

        sync.sync()

        assertFalse(stored().single().unread)
        assertTrue(notifications.shown.isEmpty())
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
    fun `a group has one conversation, whatever the order of its people`() = runBlocking {
        synced()
        val group = inbound("m1").copy(participants = listOf("+12025550142", REMOTE))
        backend.changes["start"] = page(group, group.copy(id = "m2", participants = listOf(REMOTE, "+12025550142")), cursor = "2")

        sync.sync()

        assertEquals(setOf("line1:$REMOTE,+12025550142"), notifications.shown.map { it.conversationId }.toSet())
        assertTrue(notifications.shown.all { it.group })
    }

    @Test
    fun `the feed wins over the local row, and the sent file goes`() = runBlocking {
        val file = File.createTempFile("photo", null)
        db.messageDao().upsert(
            listOf(
                MessageRecord(
                    "m1", THREAD, MessageDirection.OUTBOUND, null, "look",
                    listOf(Attachment("image/png", "a.png", localPath = file.path)), MessageStatus.QUEUED, 5,
                ),
            ),
        )
        synced(
            inbound("m1", "look", listOf(MediaRef("media-1", "image/png", "a.png")))
                .copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.DELIVERED),
        )

        val row = stored().single()
        assertEquals(MessageStatus.DELIVERED, row.status)
        assertEquals(10L, row.sentAt)
        assertEquals(listOf(Attachment("image/png", "a.png", mediaId = "media-1")), row.attachments)
        assertFalse(file.exists())
    }

    @Test
    fun `calls are added to the history without losing the telecom id`() = runBlocking {
        val dao = db.callDao()
        dao.upsert(CallRecord("c1", "telecom-1", "line1", CallDirection.INBOUND, REMOTE, 100, null, null, null))
        fun call(id: String, direction: CallDirection) = CallInfo(
            id, direction, "line1", from = "from", to = "to",
            endReason = CallEndReason.REMOTE_HANGUP, startedAt = 100, answeredAt = 110, endedAt = 160,
        )
        backend.changes[null] = ChangesPage(
            calls = listOf(call("c1", CallDirection.INBOUND), call("c2", CallDirection.OUTBOUND)), cursor = "1", hasMore = false,
        )

        sync.sync()

        val calls = dao.observeAll().first().associateBy { it.callId }
        assertEquals(setOf("c1", "c2"), calls.keys)
        assertEquals("telecom-1", calls.getValue("c1").telecomId)
        assertEquals(110L, calls.getValue("c1").answeredAt)
        assertEquals("from", calls.getValue("c1").remoteNumber)
        assertEquals("to", calls.getValue("c2").remoteNumber)
    }

    @Test
    fun `a missed call the phone did not see is announced once, with the contact name`() = runBlocking {
        backend.changes[null] = calls("old", cursor = "start")
        sync.sync()
        assertTrue(notifications.missed.isEmpty())

        backend.changes["start"] = calls("c1", cursor = "2")
        backend.changes["2"] = calls("c1", cursor = "3")
        sync.sync()
        sync.sync()
        assertEquals(listOf("c1" to "Ada"), notifications.missed)
    }

    @Test
    fun `a call that rang here, or that was not missed, is not announced`() = runBlocking {
        synced()
        db.callDao().upsert(CallRecord("rang", "telecom-1", "line1", CallDirection.INBOUND, REMOTE, 100, null, 130, CallEndReason.TIMEOUT))
        backend.changes["start"] = ChangesPage(
            calls = listOf(
                missedCall("rang"),
                missedCall("answered").copy(answeredAt = 110),
                missedCall("declined").copy(endReason = CallEndReason.DECLINED),
                missedCall("own").copy(direction = CallDirection.OUTBOUND),
            ),
            cursor = "2", hasMore = false,
        )

        sync.sync()

        assertTrue(notifications.missed.isEmpty())
        assertEquals(4, db.callDao().observeAll().first().size)
    }

    private fun calls(id: String, cursor: String) = ChangesPage(calls = listOf(missedCall(id)), cursor = cursor, hasMore = false)

    private fun missedCall(id: String) = CallInfo(
        id, CallDirection.INBOUND, "line1", from = REMOTE, to = FakeBackend.OWN_NUMBER,
        endReason = CallEndReason.CALLER_CANCELLED, startedAt = 100, endedAt = 120,
    )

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
