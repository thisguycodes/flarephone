package codes.thisguy.apps.flarephone.data

import android.net.Uri
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.backend.open
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncTest {
    private val phone = TestPhone()
    private val backend = phone.backend
    private val sync = phone.sync

    @After
    fun tearDown() = phone.db.close()

    private suspend fun statuses() = phone.thread().map { it.status }

    private fun picked(name: String, content: String) =
        OutgoingAttachment(Uri.fromFile(File(phone.context.cacheDir, name).apply { writeText(content) }), "image/jpeg", name)

    // ---- Reading ------------------------------------------------------------------------------

    @Test
    fun `every page is read and stored, also when it was interrupted`() = runBlocking {
        val numbers = List(3) { backend.put(QueueItem.NewMessage(inbound("m$it"))).number }
        backend.pageSize = 1
        backend.onRead = { if (backend.reads.size == 2) throw FakeBackend.networkError() }
        assertFalse(sync.run())
        // What was stored stays, and the timer keeps running.
        assertEquals(listOf("m0"), phone.thread().map { it.id })
        assertEquals(0, phone.upToDates)

        assertTrue(sync.run())
        assertEquals(listOf(0, numbers[0], numbers[0], numbers[1]), backend.reads.map { it.after })
        assertEquals(listOf("m0", "m1", "m2"), phone.thread().map { it.id })
        assertEquals(1, phone.upToDates)
        assertTrue(phone.notifications.notices.isEmpty())
    }

    @Test
    fun `the request carries the active key and where to push`() = runBlocking {
        phone.identity.installationId = "fid-1"
        sync.run()
        assertEquals(phone.identity.publicKey to "fid-1", backend.reads.single().let { it.publicKey to it.installationId })
    }

    @Test
    fun `the token is renewed when the backend says so`() = runBlocking {
        assertTrue(sync.run())
        assertTrue(backend.renewals.isEmpty())
        backend.renewDue = true
        assertTrue(sync.run())
        assertEquals(backend.renewals.single(), phone.identity.token.value)
    }

    @Test
    fun `without a token nothing is asked and queued texts stay`() = runBlocking {
        phone.messages.send(THREAD, "hello", emptyList())
        backend.renewDue = true
        backend.renewError = FakeBackend.unauthorized()
        backend.sendErrors += FakeBackend.unauthorized()
        assertFalse(sync.run())
        assertNull(phone.identity.token.value)
        assertEquals(listOf(MessageStatus.QUEUED), statuses())

        val reads = backend.reads.size
        assertTrue(sync.run())
        assertEquals(reads, backend.reads.size)

        backend.renewDue = false
        phone.identity.signedIn("person.1.again")
        assertTrue(sync.run())
        assertEquals(listOf(MessageStatus.SENT), statuses())
    }

    @Test
    fun `an entry pushed while the queue is being read is stored and announced once`() = runBlocking {
        backend.put(QueueItem.NewMessage(inbound("m1")))
        backend.onRead = {
            if (backend.entries.size == 1) {
                phone.push(backend.entries.single())
                phone.push(backend.put(QueueItem.NewMessage(inbound("m2"))))
            }
        }
        sync.run()
        sync.run()
        assertEquals(listOf("m1", "m2"), phone.notifications.shown.map { it.text })
        assertTrue(phone.notifications.notices.isEmpty())
    }

    @Test
    fun `runs at the same time do not disturb each other`() = runBlocking {
        backend.put(QueueItem.NewMessage(inbound("m1")))
        phone.messages.send(THREAD, "hello", emptyList())
        var running = 0
        backend.onRead = {
            assertEquals(1, ++running)
            delay(50)
            running--
        }
        List(3) { launch(Dispatchers.Default) { sync.run() } }.joinAll()
        assertEquals(1, phone.notifications.shown.size)
        assertEquals(1, backend.sendCalls.size)
    }

    // ---- Sending --------------------------------------------------------------------------------

    @Test
    fun `a message is sent once, and its entry is neither a gap nor a second message`() = runBlocking {
        phone.messages.send(THREAD, "hello", emptyList())
        assertTrue(sync.run())
        assertTrue(sync.run())

        val (sentId, request) = backend.sendCalls.single()
        val message = phone.thread().single()
        assertEquals(message.id, sentId)
        assertEquals("line1" to listOf(REMOTE), request.lineId to request.to)
        assertEquals("hello" to 1, request.text to request.attempt)
        assertEquals(MessageStatus.SENT to FakeBackend.SENT_AT, message.status to message.sentAt)
        // Known from the reply: the queue was read once per run, and nothing was announced.
        assertEquals(2, backend.reads.size)
        assertTrue(phone.notifications.shown.isEmpty())

        phone.push(backend.put(QueueItem.NewStatus(message.id, 1, MessageStatus.DELIVERED)))
        assertEquals(listOf(MessageStatus.DELIVERED), statuses())
    }

    @Test
    fun `a reply that shows a gap is followed by another read`() = runBlocking {
        phone.messages.send(THREAD, "hello", emptyList())
        backend.onSend = { backend.put(QueueItem.NewMessage(inbound("m1"))) }
        assertTrue(sync.run())
        assertEquals(2, backend.reads.size)
        assertEquals(setOf("hello", "m1"), phone.thread().map { it.text }.toSet())
        assertEquals(MessageStatus.SENT, phone.thread().single { it.text == "hello" }.status)
        assertTrue(backend.entries.isEmpty())
    }

    @Test
    fun `a text that another phone has sent already gets the status it has there`() = runBlocking {
        phone.messages.send(THREAD, "hello", emptyList())
        val id = phone.thread().single().id
        backend.receipts = false
        backend.onSend = { phone.queue.accept(backend.put(QueueItem.NewStatus(id, 1, MessageStatus.FAILED))) }
        assertTrue(sync.run())
        assertEquals(listOf(MessageStatus.FAILED), statuses())
        assertEquals(1, backend.sendCalls.size)
    }

    @Test
    fun `a reply without an entry settles the message, too`() = runBlocking {
        backend.receipts = false
        phone.messages.send(THREAD, "hello", emptyList())
        assertTrue(sync.run())
        assertEquals(listOf(MessageStatus.SENT), statuses())
        assertEquals(1, backend.reads.size)
    }

    @Test
    fun `a temporary failure holds back its conversation only, and the same id is sent again`() = runBlocking {
        for (error in listOf(FakeBackend.networkError(), FakeBackend.unauthorized())) {
            val phone = TestPhone()
            phone.messages.send(THREAD, "one", emptyList())
            phone.messages.send(THREAD, "two", emptyList())
            phone.messages.send(OTHER, "other", emptyList())
            phone.backend.sendErrors += error

            assertFalse(phone.sync.run())
            assertEquals(listOf("one", "other"), phone.backend.sendCalls.map { it.second.text })
            assertEquals(listOf(MessageStatus.QUEUED, MessageStatus.QUEUED), phone.thread().map { it.status })

            phone.backend.sendCalls.clear()
            val ids = phone.thread().map { it.id }
            assertTrue(phone.sync.run())
            assertEquals(ids, phone.backend.sendCalls.map { it.first })
            assertEquals(listOf("one", "two"), phone.backend.sendCalls.map { it.second.text })
            phone.db.close()
        }
    }

    @Test
    fun `a run that replaces the running one does not start its upload again`() = runBlocking {
        val upload = CompletableDeferred<Unit>()
        backend.onSend = { upload.await() }
        phone.messages.send(THREAD, "photo", listOf(picked("a.jpg", "A")))
        val replaced = launch(start = CoroutineStart.UNDISPATCHED) { sync.run() }
        withTimeout(5_000) { while (backend.sendCalls.isEmpty()) delay(5) }
        replaced.cancel()

        // News does not wait for it.
        backend.put(QueueItem.NewMessage(inbound("m1")))
        val next = async(start = CoroutineStart.UNDISPATCHED) { sync.run() }
        withTimeout(5_000) { while (phone.notifications.shown.isEmpty()) delay(5) }
        upload.complete(Unit)
        assertTrue(next.await())
        assertEquals(1, backend.sendCalls.size)
        assertEquals(MessageStatus.SENT, phone.thread().single { it.text == "photo" }.status)
    }

    @Test
    fun `a rejected message fails without blocking the ones behind it, and can be sent again`() = runBlocking {
        phone.messages.send(THREAD, "one", listOf(picked("1.jpg", "first")))
        phone.messages.send(THREAD, "two", emptyList())
        backend.sendErrors += BackendException(400, "invalid_request", "bad destination")
        assertTrue(sync.run())
        val failed = phone.thread().single { it.text == "one" }
        assertEquals(MessageStatus.FAILED, failed.status)
        assertEquals(MessageStatus.SENT, phone.thread().single { it.text == "two" }.status)

        phone.messages.retry(failed.id)
        assertTrue(sync.run())
        assertEquals(failed.id to 2, backend.sendCalls.last().let { it.first to it.second.attempt })
        assertEquals(listOf("1.jpg" to "first"), backend.sentFiles.last())
        assertEquals(listOf(MessageStatus.SENT, MessageStatus.SENT), statuses())
    }

    @Test
    fun `a failed message of another phone is sent again once its files are here`() = runBlocking {
        val entry = backend.put(QueueItem.NewMessage(outbound("m1", MessageStatus.FAILED, media = arrayOf(MediaRef("image/png", "a.png")))))
        phone.queue.accept(entry)
        phone.messages.retry("m1")
        backend.downloadError = FakeBackend.networkError()
        assertFalse(sync.run())
        assertTrue(backend.sendCalls.isEmpty())

        backend.downloadError = null
        backend.putFile(entry, 0, "m1/0", "picture")
        sync.run()
        assertTrue(sync.run())
        assertEquals(listOf("a.png" to "picture"), backend.sentFiles.single())
        assertEquals(2, backend.sendCalls.single().second.attempt)
    }

    @Test
    fun `attachments are sent in order and kept, and a missing one fails the message`() = runBlocking {
        val names = listOf("1.jpg", "2.jpg", "3.jpg")
        phone.messages.send(THREAD, null, names.map { picked(it, "content of $it") })
        assertTrue(sync.run())
        assertEquals(names.map { it to "content of $it" }, backend.sentFiles.single())
        val sent = phone.thread().single()
        assertEquals(List(3) { Place.HERE }, sent.attachments.map { it.place })
        assertEquals("content of 2.jpg", phone.context.messageFile(sent.id, 1).readText())

        phone.messages.send(THREAD, "gone", listOf(picked("4.jpg", "")))
        phone.context.messageFile(phone.thread().single { it.text == "gone" }.id, 0).delete()
        assertTrue(sync.run())
        assertEquals(MessageStatus.FAILED, phone.thread().single { it.text == "gone" }.status)
        assertEquals(1, backend.sendCalls.size)
    }

    // ---- Read marks and files -------------------------------------------------------------------

    @Test
    fun `what was read offline is reported later, in one go`() = runBlocking {
        for (i in 1..3) phone.queue.accept(backend.put(QueueItem.NewMessage(inbound("m$i"))))
        backend.readMarkError = FakeBackend.networkError()
        phone.messages.markRead(THREAD)
        assertEquals(1, phone.syncRequests)
        assertFalse(sync.run())
        assertEquals(List(3) { ReadState.READ_HERE }, phone.thread().map { it.read })

        backend.readMarkError = null
        assertTrue(sync.run())
        assertTrue(sync.run())
        assertEquals(listOf(setOf("m1", "m2", "m3")), backend.readMarks.map { it.toSet() })
        assertEquals(List(3) { ReadState.READ }, phone.thread().map { it.read })
        assertTrue(backend.entries.isEmpty())
    }

    @Test
    fun `one report has at most 200 messages`() = runBlocking {
        for (i in 1..201) {
            val direction = MessageDirection.INBOUND
            phone.db.messageDao().upsert(
                MessageRecord("m$i", THREAD, direction, REMOTE, "", emptyList(), MessageStatus.RECEIVED, 1, 1, ReadState.READ_HERE),
            )
        }
        backend.receipts = false
        assertTrue(sync.run())
        assertEquals(listOf(200, 1), backend.readMarks.map { it.size })
    }

    @Test
    fun `pictures are fetched, and one that will never come is marked`() = runBlocking {
        val photo = MediaRef("image/png")
        val entry = backend.put(QueueItem.NewMessage(inbound("m1", null, photo, photo, photo, photo)))
        backend.putFile(entry, 0, "m1/0", "picture")
        // Swapped, for an unknown key, and missing.
        backend.putFile(entry, 1, "m1/0", "picture")
        backend.putFile(entry, 2, "m1/2", "picture", SealingKey.generate().publicKey)
        backend.downloadError = FakeBackend.networkError()
        assertFalse(sync.run())
        assertEquals(List(4) { Place.AT_SERVER }, phone.thread().single().attachments.map { it.place })

        backend.downloadError = null
        assertTrue(sync.run())
        assertEquals(listOf(Place.HERE, Place.GONE, Place.GONE, Place.GONE), phone.thread().single().attachments.map { it.place })
        assertEquals("picture", phone.context.messageFile("m1", 0).readText())
        assertTrue(Notice.GAP !in phone.notifications.notices)
    }

    // ---- Confirming -------------------------------------------------------------------------------

    private suspend fun receive(id: String, vararg media: MediaRef) =
        backend.put(QueueItem.NewMessage(inbound(id, id, *media))).also { assertTrue(phone.queue.accept(it)) }

    @Test
    fun `what is stored is confirmed by the same run, once`() = runBlocking {
        backend.put(QueueItem.NewMessage(inbound("m1")))
        phone.messages.send(THREAD, "hello", emptyList())
        repeat(2) { assertTrue(sync.run()) }
        // The own text, too.
        assertEquals(listOf(phone.last()), backend.confirmed.map { it.number })
        assertTrue(backend.entries.isEmpty())
        assertEquals(phone.last(), phone.state().confirmed)
    }

    @Test
    fun `a text whose picture is not here is not confirmed, and none after it`() = runBlocking {
        receive("m1")
        val second = receive("m2", MediaRef("image/png"))
        receive("m3")
        backend.putFile(second, 0, "m2/0", "picture")
        backend.downloadError = FakeBackend.networkError()
        assertFalse(sync.run())
        assertEquals(second.number - 1, backend.confirmed.single().number)
        assertEquals(listOf("m2", "m3"), backend.entries.map { (phone.identity.open<QueueItem>(it.keyId, it.payload, Sealing.ENTRY) as QueueItem.NewMessage).message.id })

        backend.downloadError = null
        assertTrue(sync.run())
        assertEquals("picture", phone.context.messageFile("m2", 0).readText())
        assertEquals(phone.last(), backend.confirmed.last().number)
    }

    @Test
    fun `a confirmation that fails comes with the next run`() = runBlocking {
        receive("m1")
        backend.onConfirm = { throw FakeBackend.networkError() }
        assertFalse(sync.run())
        assertEquals(0, phone.state().confirmed)
        backend.onConfirm = {}
        assertTrue(sync.run())
        assertEquals(phone.last(), phone.state().confirmed)
    }

    @Test
    fun `a new key takes over when the backend asks for it, and the last one stays for what is on its way`() = runBlocking {
        val first = phone.identity.publicKey
        receive("m1")
        backend.rotateDue = true
        assertTrue(sync.run())
        val second = phone.identity.publicKey
        assertNotEquals(first, second)
        assertTrue(sync.run())
        assertEquals(second, backend.reads.last().publicKey)
        assertTrue(phone.queue.accept(backend.put(QueueItem.NewMessage(inbound("m2")), first)))

        backend.rotateDue = true
        assertTrue(sync.run())
        assertNull(phone.identity.key(Sealing.keyId(first)))
        assertNotNull(phone.identity.key(Sealing.keyId(second)))
        assertEquals(listOf("m1", "m2"), phone.thread().map { it.id })
    }

    @Test
    fun `keys do not change while something waits that may need them`() = runBlocking {
        val key = phone.identity.publicKey
        receive("m1")
        backend.rotateDue = true
        backend.onConfirm = { backend.put(QueueItem.NewMessage(inbound("m2"))) }
        assertTrue(sync.run())
        assertEquals(key, phone.identity.publicKey)

        backend.onConfirm = {}
        backend.rotateDue = true
        assertTrue(sync.run())
        assertNotEquals(key, phone.identity.publicKey)
        assertTrue(phone.notifications.notices.isEmpty())
    }
}
