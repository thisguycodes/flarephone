package codes.thisguy.apps.flarephone.data

import android.net.Uri
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Two phones of one user, each with its own queue, and the file between them. */
@RunWith(RobolectricTestRunner::class)
class HistoryTest {
    private val old = TestPhone(name = "old")
    private val new = TestPhone(name = "new")
    private val picture = MediaRef("image/png", "sunset.png")

    init {
        old.backend.otherKeys += new.identity.publicKey
        new.backend.otherKeys += old.identity.publicKey
    }

    private suspend fun TestPhone.receive(item: QueueItem) = backend.put(item).also { assertTrue(queue.accept(it)) }

    private suspend fun TestPhone.receivePicture(id: String, content: String) {
        val entry = receive(QueueItem.NewMessage(inbound(id, null, picture)))
        backend.putFile(entry, 0, "$id/0", content)
        assertTrue(sync.run())
    }

    private suspend fun TestPhone.message(id: String) = db.messageDao().byIds(listOf(id)).single()
    private fun TestPhone.content(id: String) = context.messageFile(id, 0).readText()

    /** As it goes through the camera. */
    private suspend fun code() = PairingCode.parse(PairingCode.ADDRESS + new.history.newCode()!!.digits + "123")!!

    private suspend fun fileFor(code: PairingCode) = old.history.write(code) {}!!
    private suspend fun open(file: File, code: PairingCode, progress: (Float) -> Unit = {}) =
        new.history.read(code, Uri.fromFile(file), progress)

    private suspend fun TestPhone.everything() = db.messageDao().all() to db.callDao().all()

    @Test
    fun `the new phone has everything, and a second time changes nothing`() = runBlocking {
        old.receive(QueueItem.NewMessage(inbound("read")))
        old.messages.markRead(THREAD)
        old.receive(QueueItem.NewMessage(inbound("unread")))
        old.receive(QueueItem.NewMessage(outbound("delivered", MessageStatus.DELIVERED, attempt = 2)))
        old.receivePicture("picture", "x".repeat(200_000))
        // Its file never comes.
        old.receive(QueueItem.NewMessage(inbound("gone", null, picture)))
        old.receive(started("missed"))
        old.receive(ended("missed"))
        old.receive(started("answered"))
        old.receive(ended("answered", CallEndReason.REMOTE_HANGUP, answeredAt = 110))
        old.receive(started("going on"))

        val code = code()
        val steps = mutableListOf<Float>()
        val file = old.history.write(code) { steps += it }!!
        assertEquals("Flarephone messages", file.name)
        assertEquals(1f, steps.last())
        // The old phone has first fetched what waited for it alone.
        assertEquals(Place.GONE, old.message("gone").attachments.single().place)
        for (text in listOf("unread", "sunset", REMOTE, "xxxxxxxx")) assertFalse(text, file.readBytes().decodeToString().contains(text))

        steps.clear()
        assertEquals(Received.ALL, open(file, code) { steps += it })
        assertEquals(1f, steps.last())
        val (messages, calls) = new.everything()
        assertEquals(old.everything(), messages to calls)
        assertEquals(5, messages.size)
        assertEquals("x".repeat(200_000), new.content("picture"))
        assertEquals(ReadState.UNREAD, new.message("unread").read)
        assertEquals(listOf("missed"), calls.filter { it.missed }.map { it.callId })
        assertEquals(emptyList<Any>(), new.notifications.shown + new.notifications.missed + new.notifications.notices)

        assertEquals(Received.ALL, open(file, code))
        assertEquals(messages to calls, new.everything())
        assertEquals(emptyList<File>(), File(new.context.cacheDir, "history").walk().filter { it.isFile }.toList())
    }

    @Test
    fun `nothing that the new phone has gets older, and what it lacks is filled in`() = runBlocking {
        for (phone in listOf(old, new)) {
            phone.receive(QueueItem.NewMessage(outbound("text", MessageStatus.SENT)))
            phone.receive(QueueItem.NewMessage(inbound("seen")))
            phone.receive(started("call"))
        }
        old.receivePicture("lost here", "picture")
        old.receivePicture("still to come", "picture")
        new.receive(QueueItem.NewMessage(inbound("lost here", null, picture)))
        assertTrue(new.sync.run())
        assertEquals(Place.GONE, new.message("lost here").attachments.single().place)
        val code = code()
        val file = fileFor(code)

        // All of this is newer than the file.
        new.receive(QueueItem.NewStatus("text", 1, MessageStatus.DELIVERED))
        new.messages.markRead(THREAD)
        new.receive(ended("call", CallEndReason.DECLINED))
        new.receive(QueueItem.NewMessage(inbound("still to come", null, picture)))
        new.messages.send(THREAD, "written here", emptyList())
        val before = new.db.messageDao().all().associateBy { it.id }

        assertEquals(Received.ALL, open(file, code))
        assertEquals(MessageStatus.DELIVERED, new.message("text").status)
        assertEquals(ReadState.READ_HERE, new.message("seen").read)
        assertEquals(CallEndReason.DECLINED, new.db.callDao().byId("call")!!.endReason)
        assertEquals(Place.HERE to "picture", new.message("lost here").attachments.single().place to new.content("lost here"))
        // The sync fetches it.
        assertEquals(before["still to come"], new.message("still to come"))
        assertEquals(before.values.single { it.text == "written here" }, new.db.messageDao().all().single { it.text == "written here" })
        assertEquals(before.size, new.db.messageDao().all().size)
    }

    /** They come between the making of the file and its arrival, for messages that the new phone does not have yet. */
    @Test
    fun `status and read marks that came too early count after all`() = runBlocking {
        old.receive(QueueItem.NewMessage(outbound("text", MessageStatus.SENT)))
        old.receive(QueueItem.NewMessage(inbound("question")))
        val code = code()
        val file = fileFor(code)
        new.receive(QueueItem.NewStatus("text", 1, MessageStatus.FAILED))
        new.receive(QueueItem.Read(listOf("question")))
        // Android may have ended the process since the code was made: nothing in memory counts.
        fun restarted() = new.run { Sync(context, db, backend, identity, TokenRenewal(identity, backend), queue, upToDate = {}) }
        assertTrue(restarted().run())
        assertEquals(2, new.backend.entries.size)

        val requests = new.syncRequests
        assertEquals(Received.ALL, open(file, code))
        assertEquals(MessageStatus.SENT, new.message("text").status)
        assertEquals(requests + 1, new.syncRequests)
        assertTrue(restarted().run())
        assertEquals(MessageStatus.FAILED, new.message("text").status)
        assertEquals(ReadState.READ, new.message("question").read)
        assertEquals(0, new.backend.entries.size)
        assertEquals(emptyList<Any>(), new.notifications.notices)
    }

    @Test
    fun `what was asked for before the queue is started over does not skip what came before it`() = runBlocking {
        old.receive(QueueItem.NewMessage(outbound("text", MessageStatus.SENT)))
        val code = code()
        val file = fileFor(code)
        new.receive(QueueItem.NewStatus("text", 1, MessageStatus.DELIVERED))
        new.backend.put(QueueItem.NewMessage(inbound("news")))
        // The import ends while the reply is on its way.
        new.backend.onRead = {
            new.backend.onRead = {}
            assertEquals(Received.ALL, open(file, code))
        }
        assertTrue(new.sync.run())
        assertEquals(0L, new.last())
        assertEquals(2, new.backend.entries.size)
        assertTrue(new.sync.run())
        assertEquals(MessageStatus.DELIVERED, new.message("text").status)
        assertEquals(listOf("news"), new.notifications.shown.map { it.text })
        assertEquals(0, new.backend.entries.size)
    }

    @Test
    fun `without a file nothing is held back once the code is gone`() = runBlocking {
        code()
        new.receive(QueueItem.NewMessage(inbound("news")))
        assertTrue(new.sync.run())
        assertEquals(1, new.backend.entries.size)
        val requests = new.syncRequests
        repeat(2) { new.history.stopExpecting() }
        assertEquals(requests + 1, new.syncRequests)
        assertTrue(new.sync.run())
        assertEquals(0, new.backend.entries.size)
        assertEquals(listOf("news"), new.notifications.shown.map { it.text })
    }

    @Test
    fun `what is still to be sent is left to the old phone`() = runBlocking {
        // Written while the file is made.
        old.backend.onRead = { old.messages.send(THREAD, "late", emptyList()).also { old.backend.onRead = {} } }
        old.backend.sendErrors += FakeBackend.networkError()
        val code = code()
        assertThrows(IOException::class.java) { runBlocking { fileFor(code) } }
        assertEquals(1, old.db.messageDao().queued().size)

        val out = File.createTempFile("history", null)
        out.outputStream().use { old.history.write(it, new.identity.publicKey, code) {} }
        assertEquals(Received.ALL, open(out, code))
        assertEquals(0, new.db.messageDao().count())
    }

    @Test
    fun `only the phone with the code can open it, and only its owner's history`() = runBlocking {
        old.receive(QueueItem.NewMessage(inbound("text")))
        val code = code()
        val file = fileFor(code)
        suspend fun refused(file: File, code: PairingCode) {
            assertEquals(Received.WRONG_FILE, open(file, code))
            assertEquals(0, new.db.messageDao().count())
        }
        // The same phone with its next code, another phone, some other file.
        refused(file, code())
        refused(file, PairingCode(SealingKey.generate().publicKey))
        refused(File.createTempFile("other", null).apply { writeText("hello") }, code)
        refused(File.createTempFile("empty", null), code)
        old.db.stateDao().save(old.state().copy(ownerId = "2"))
        refused(fileFor(code), code)
        assertEquals(Received.ALL, open(file, code))
    }

    @Test
    fun `no file is made for a phone that is not the user's`() = runBlocking {
        assertNull(old.history.write(PairingCode(SealingKey.generate().publicKey)) {})
        assertTrue(new.history.isOwn(code()))
        assertFalse(old.history.isOwn(code()))
    }

    @Test
    fun `a file that is cut short brings what it has, and the whole one the rest`() = runBlocking {
        repeat(250) { old.receive(QueueItem.NewMessage(inbound("text %03d".format(it), "x".repeat(1_000)))) }
        old.receivePicture("z", "y".repeat(300_000))
        val code = code()
        val file = fileFor(code)
        val part = File.createTempFile("part", null).apply { writeBytes(file.readBytes().copyOf(230_000)) }
        assertEquals(Received.INCOMPLETE, open(part, code))
        val some = new.db.messageDao().count()
        assertTrue("$some", some in 100..200 && some % 100 == 0)
        assertEquals(Received.INCOMPLETE, new.history.read(code, Uri.fromFile(File("/nowhere")), {}))

        assertEquals(Received.ALL, open(file, code))
        assertEquals(old.everything(), new.everything())
        assertEquals("y".repeat(300_000), new.content("z"))
    }

    @Test
    fun `the code outlives a change of the key, and the backend hears of the new key at once`() = runBlocking {
        old.receive(QueueItem.NewMessage(inbound("text")))
        val code = code()
        val file = fileFor(code)
        new.history.stopExpecting()
        new.backend.rotateDue = true
        new.receive(QueueItem.NewMessage(inbound("news")))
        assertTrue(new.sync.run())
        assertFalse(code.isFor(new.identity.publicKey))
        assertNotNull(new.identity.key(code.keyId))
        assertEquals(new.identity.publicKey, new.backend.reads.last().publicKey)
        assertEquals(Received.ALL, open(file, code))
        assertEquals(2, new.db.messageDao().count())
        assertEquals(1_120 + 32 + 16, Sealing.seal(new.identity.publicKey, ByteArray(32), code.purpose).size)
    }

    @Test
    fun `a file is deleted after a day, not while the other phone may still fetch it`() = runBlocking {
        val first = fileFor(code())
        val second = fileFor(code())
        assertTrue(first.isFile)
        first.parentFile!!.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2))
        old.history.deleteOldFiles()
        assertFalse(first.exists())
        assertTrue(second.isFile)
    }
}
