package codes.thisguy.apps.flarephone.messaging

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.Conversation
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.DefaultChangeSync
import codes.thisguy.apps.flarephone.data.FakeBackend
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.MessageItem
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.RecordingNotifications
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DefaultMessageRepositoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend()
    private val session = FakeSession(backend)
    private val notifications = RecordingNotifications()
    private val scheduler = object : SendScheduler {
        val enqueued = mutableListOf<Pair<String, String>>()
        override fun enqueue(messageId: String, conversationId: String) {
            enqueued += messageId to conversationId
        }

        val read = mutableListOf<Pair<String, String>>()
        override fun enqueueRead(messageId: String, conversationId: String) {
            read += messageId to conversationId
        }
    }
    private var syncRequests = 0
    private var now = 5_000_000L
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val repository = DefaultMessageRepository(
        context, db, backend, session, notifications,
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        requestSync = { syncRequests++ },
        scheduler,
        clock = { now++ },
    )

    @After
    fun tearDown() = db.close()

    private suspend fun newThread(vararg participants: String = arrayOf(REMOTE)) =
        repository.conversationFor("line1", participants.toList())

    private suspend fun thread(): List<MessageItem> = repository.messages(THREAD).first()

    private suspend fun row(id: String) = db.messageDao().byId(id)

    private suspend fun sendText(text: String = "hello"): String {
        repository.send(newThread(), text, emptyList())
        return scheduler.enqueued.last().first
    }

    /** [messages] arrive through the change feed. */
    private suspend fun receive(vararg messages: Message, unread: Int = messages.size) {
        val conversation = Conversation(THREAD, "line1", listOf(REMOTE), unread)
        backend.changes[db.syncStateDao().cursor()] =
            ChangesPage(messages.toList(), listOf(conversation), cursor = "c${now++}", hasMore = false)
        DefaultChangeSync(db, backend, session, notifications, FakeContactNames()).sync()
    }

    private fun inbound(id: String, text: String?, vararg media: MediaRef) = Message(
        id, THREAD, MessageDirection.INBOUND, REMOTE, listOf(FakeBackend.OWN_NUMBER), text, media.toList(),
        MessageStatus.RECEIVED, sentAt = now++,
    )

    // ---- Sending ------------------------------------------------------------------------------

    @Test
    fun `send stores a queued row, and the status comes through the feed`() = runBlocking {
        val id = sendText()

        val queued = thread().single()
        assertEquals(id, queued.id)
        assertEquals(MessageStatus.QUEUED, queued.status)
        assertEquals(FakeBackend.OWN_NUMBER, queued.from)
        assertEquals(listOf(id to THREAD), scheduler.enqueued)
        assertTrue(backend.sendCalls.isEmpty())

        assertEquals(SendOutcome.DONE, repository.deliver(id))

        val (sentId, request) = backend.sendCalls.single()
        assertEquals(id, sentId)
        assertEquals("line1", request.lineId)
        assertEquals(listOf(REMOTE), request.to)
        assertNull(request.replaces)
        assertEquals(1, syncRequests)
        assertEquals("hello", repository.conversations.first().single().snippet)

        receive(inbound(id, "hello").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.SENT), unread = 0)
        assertEquals(MessageStatus.SENT, thread().single().status)

        // A worker that runs again after success must not send twice.
        assertEquals(SendOutcome.DONE, repository.deliver(id))
        assertEquals(1, backend.sendCalls.size)
    }

    @Test
    fun `temporary failures keep the row queued and repeat the same id`() = runBlocking {
        val id = sendText()
        backend.sendErrors += FakeBackend.networkError()
        backend.sendErrors += BackendException(503, "http_503", "unavailable")

        assertEquals(SendOutcome.RETRY, repository.deliver(id))
        assertEquals(SendOutcome.RETRY, repository.deliver(id))
        assertEquals(MessageStatus.QUEUED, row(id)?.status)
        assertEquals(0, syncRequests)
        assertEquals(SendOutcome.DONE, repository.deliver(id))

        assertEquals(listOf(id, id, id), backend.sendCalls.map { it.first })
    }

    @Test
    fun `a rejected message fails without blocking the ones behind it`() = runBlocking {
        val id = sendText()
        backend.sendErrors += BackendException(400, "invalid_request", "bad destination")

        assertEquals(SendOutcome.DONE, repository.deliver(id))

        assertEquals(MessageStatus.FAILED, row(id)?.status)
        assertEquals("invalid_request", row(id)?.errorCode)
        assertEquals(SendOutcome.DONE, repository.deliver(id))
        assertEquals(1, backend.sendCalls.size)
    }

    @Test
    fun `the last attempt fails the message, unless the feed knows better`() = runBlocking {
        val lost = sendText()
        backend.sendErrors += FakeBackend.networkError()
        assertEquals(SendOutcome.DONE, repository.deliver(lost, finalAttempt = true))
        assertEquals(BackendException.NETWORK, row(lost)?.errorCode)

        receive(inbound(lost, "hello").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.DELIVERED))
        assertEquals(MessageStatus.DELIVERED, row(lost)?.status)
        assertNull(row(lost)?.errorCode)
    }

    @Test
    fun `retry sends a new message that replaces the failed one`() = runBlocking {
        val picked = File(context.cacheDir, "picked.jpg").apply { writeBytes(byteArrayOf(1)) }
        repository.send(newThread(), "look", listOf(OutgoingAttachment(picked.path, "image/jpeg", null)))
        val failed = thread().single()
        backend.sendErrors += BackendException(400, "invalid_request", "no")
        repository.deliver(failed.id)

        repository.retry(failed.id)

        val retried = thread().single()
        assertNotEquals(failed.id, retried.id)
        assertEquals(MessageStatus.QUEUED, retried.status)
        assertEquals("look", retried.text)
        assertEquals(failed.attachments.single().localPath, retried.attachments.single().localPath)
        assertEquals(retried.id to THREAD, scheduler.enqueued.last())

        assertEquals(SendOutcome.DONE, repository.deliver(retried.id))
        val (id, request) = backend.sendCalls.last()
        assertEquals(retried.id, id)
        assertEquals(failed.id, request.replaces)
        // Uploaded again: the backend may have deleted the first upload, which no message uses.
        assertEquals(listOf("media-2"), request.mediaIds)
    }

    @Test
    fun `a message is queued even if the screen is left while its attachment is being copied`() = runBlocking {
        val id = newThread()
        val reading = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val uri = Uri.parse("content://cloud/photo")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            reading.complete(Unit)
            finish.await()
            byteArrayOf(1, 2).inputStream()
        }
        val screen = launch(Dispatchers.Default) {
            repository.send(id, "look", listOf(OutgoingAttachment(uri.toString(), "image/jpeg", null)))
        }
        reading.await()
        screen.cancel()
        finish.countDown()

        val message = withTimeout(5_000) { repository.messages(id).first { it.isNotEmpty() } }.single()
        assertEquals(2, File(message.attachments.single().localPath!!).length())
        withTimeout(5_000) { while (scheduler.enqueued.isEmpty()) delay(10) }
        assertEquals(listOf(message.id to id), scheduler.enqueued)
    }

    @Test
    fun `a retry of a message that did go out is dropped`() = runBlocking {
        val failed = sendText()
        backend.sendErrors += FakeBackend.networkError()
        repository.deliver(failed, finalAttempt = true)
        repository.retry(failed)
        backend.sendErrors += BackendException(409, BackendException.ALREADY_SENT, "sent")

        assertEquals(SendOutcome.DONE, repository.deliver(scheduler.enqueued.last().first))

        assertTrue(thread().isEmpty())
        assertEquals(1, syncRequests)
    }

    @Test
    fun `retry ignores messages that are not failed`() = runBlocking {
        val id = sendText()
        repository.retry(id)
        assertEquals(1, scheduler.enqueued.size)
        assertEquals(id, thread().single().id)
    }

    @Test
    fun `attachments are copied, uploaded once and sent in order`() = runBlocking {
        val picked = (1..3).map { n -> File(context.cacheDir, "$n.jpg").apply { writeBytes(byteArrayOf(n.toByte())) } }
        repository.send(newThread(), null, picked.map { OutgoingAttachment(it.path, "image/jpeg", it.name) })
        val id = scheduler.enqueued.single().first

        val attachments = thread().single().attachments
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), attachments.map { it.fileName })
        assertTrue(attachments.all { it.localPath!!.startsWith(context.filesDir.path) })
        picked.forEach { it.delete() }
        assertEquals("Photo", repository.conversations.first().single().snippet)

        backend.sendErrors += FakeBackend.networkError()
        assertEquals(SendOutcome.RETRY, repository.deliver(id))
        assertEquals(SendOutcome.DONE, repository.deliver(id))

        assertEquals(listOf<Byte>(1, 2, 3), backend.uploads.map { it.single() })
        assertEquals(listOf("media-1", "media-2", "media-3"), backend.sendCalls.last().second.mediaIds)
        assertEquals(listOf<String?>("media-1", "media-2", "media-3"), thread().single().attachments.map { it.mediaId })
    }

    @Test
    fun `missing attachment file fails the message`() = runBlocking {
        val picked = File(context.cacheDir, "gone.jpg").apply { writeBytes(byteArrayOf(9)) }
        repository.send(newThread(), "see this", listOf(OutgoingAttachment(picked.path, "image/jpeg", null)))
        val message = thread().single()
        File(message.attachments.single().localPath!!).delete()

        assertEquals(SendOutcome.DONE, repository.deliver(message.id))
        assertEquals(DefaultMessageRepository.ERROR_ATTACHMENT, row(message.id)?.errorCode)
        assertTrue(backend.sendCalls.isEmpty())
    }

    // ---- Conversations ------------------------------------------------------------------------

    @Test
    fun `a new thread without messages can be looked up but is not listed`() = runBlocking {
        val id = newThread("+12025550142", REMOTE)

        assertEquals("line1:$REMOTE,+12025550142", id)
        assertEquals(id, newThread(REMOTE, "+12025550142"))
        assertTrue(repository.conversations.first().isEmpty())
        val conversation = repository.conversation(id).first()!!
        assertEquals("line1", conversation.lineId)
        assertEquals(listOf(REMOTE, "+12025550142"), conversation.participants)
        assertEquals("", conversation.snippet)
        assertNull(repository.conversation("gone").first())
    }

    @Test
    fun `opening a known thread keeps its state`() = runBlocking {
        receive(inbound("in-1", "one"), unread = 1)
        assertEquals(THREAD, newThread())
        assertEquals(1, repository.conversation(THREAD).first()?.unreadCount)
        assertEquals("one", repository.conversation(THREAD).first()?.snippet)
    }

    @Test
    fun `conversations show their newest message and are sorted by it`() = runBlocking {
        val other = newThread("+12025550142")
        sendText("first")
        repository.send(other, "second", emptyList())
        assertEquals(listOf(other, THREAD), repository.conversations.first().map { it.id })

        receive(inbound("in-1", "third"), inbound("in-2", null, MediaRef("media-1", "video/mp4")))

        assertEquals(listOf(THREAD, other), repository.conversations.first().map { it.id })
        assertEquals(listOf("Video", "second"), repository.conversations.first().map { it.snippet })
    }

    // ---- Read state and media -----------------------------------------------------------------

    @Test
    fun `markRead clears unread locally and reports the newest inbound message once`() = runBlocking {
        receive(inbound("in-1", "one"), inbound("in-2", "two"))
        sendText()

        repository.markRead(THREAD)
        repository.markRead(THREAD)

        assertEquals(0, repository.conversations.first().single().unreadCount)
        assertEquals(listOf("in-2" to THREAD), scheduler.read)
        assertEquals(listOf(THREAD), notifications.cancelled)
    }

    @Test
    fun `ensureDownloaded caches media under filesDir`() = runBlocking {
        receive(inbound("in-1", null, MediaRef("media/7", "image/png")))

        val path = repository.ensureDownloaded("media/7")
        val again = repository.ensureDownloaded("media/7")

        assertEquals(path, again)
        assertEquals(1, backend.downloads)
        assertEquals(File(context.filesDir, "media"), File(path).parentFile)
        assertEquals("media/7", File(path).readText())
        assertEquals(path, thread().single().attachments.single().localPath)
    }

    private companion object {
        const val REMOTE = "+12025550123"
        const val THREAD = "line1:$REMOTE"
    }
}
