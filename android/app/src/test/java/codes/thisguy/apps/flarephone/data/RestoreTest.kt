package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.data.Attachment.Place
import codes.thisguy.apps.flarephone.data.Backup.Result
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val DECEMBER = 1_798_000_000_000

@RunWith(RobolectricTestRunner::class)
class RestoreTest {
    private val old = TestPhone(name = "old")
    private val phones = mutableListOf(old)

    @After
    fun tearDown() = phones.forEach { it.db.close() }

    /** Another phone of the same user, just signed in. */
    private fun newPhone(name: String = "new", key: ByteArray? = old.key) =
        TestPhone(name = name, restored = false, drive = old.drive, passkeys = old.passkeys, key = key).also {
            phones += it
            it.backend.others[old.identity.deviceId] = old.backend
        }

    private suspend fun TestPhone.receive(id: String, vararg media: MediaRef) =
        backend.put(QueueItem.NewMessage(inbound(id, id, *media, sentAt = DECEMBER))).also { assertTrue(queue.accept(it)) }

    private suspend fun TestPhone.settle() {
        assertTrue(restore.run())
        assertTrue(sync.run())
    }

    @Test
    fun `a new phone gets the history, silently`() = runBlocking {
        old.receive("m1")
        old.messages.markRead(THREAD)
        old.receive("m2")
        old.queue.accept(old.backend.put(started("c1")))
        old.queue.accept(old.backend.put(ended("c1")))
        old.messages.send(OTHER, "unsent", emptyList())
        assertEquals(Result.COMPLETE, old.backup.run())

        val new = newPhone()
        new.settle()
        assertEquals(listOf(ReadState.READ, ReadState.UNREAD), new.thread().map { it.read })
        val call = new.db.callDao().all().single()
        assertEquals(REMOTE to true, call.remoteNumber to call.missed)
        assertEquals(MessageStatus.FAILED, new.thread(OTHER).single().status)
        assertTrue(new.backend.sendCalls.isEmpty())
        assertTrue(new.notifications.run { shown.isEmpty() && missed.isEmpty() && notices.isEmpty() })

        // Its own set is there at once, without a charger.
        val cipher = new.cipher()
        assertTrue(old.drive.names.containsAll(listOf(cipher.keysName(new.identity.deviceId), cipher.monthName(new.identity.deviceId, "2026-12"))))

        // Trying again counts from the attempt before.
        new.messages.retry(new.thread(OTHER).single().id)
        assertTrue(new.sync.run())
        assertEquals(1, new.backend.sendCalls.single().second.attempt)
    }

    @Test
    fun `what waits for the lost phone comes, too, and is announced once`() = runBlocking {
        old.receive("m1")
        old.backup.run()
        // Never reached the old phone.
        val waiting = old.backend.put(QueueItem.NewMessage(inbound("m2", "m2", MediaRef("image/png"), sentAt = DECEMBER)))
        old.backend.putFile(waiting, 0, "m2/0", "picture")
        old.backend.put(QueueItem.NewStatus("o1", 1, MessageStatus.DELIVERED))

        val new = newPhone()
        // Sync may read the adopted entries before the restore is through.
        new.backend.onAdopt = { new.sync.run() }
        new.settle()
        assertEquals(listOf(old.identity.deviceId), new.backend.adopted)
        assertEquals(listOf("m1", "m2"), new.thread().map { it.id })
        assertEquals("picture", new.context.messageFile("m2", 0).readText())
        assertEquals(listOf("m2"), new.notifications.shown.map { it.text })
        assertTrue(new.notifications.notices.isEmpty())
        assertNotNull(new.identity.key(old.identity.keys.single().id))
    }

    @Test
    fun `texts arrive and are announced while Drive refuses, and nothing is confirmed`() = runBlocking {
        val new = newPhone()
        old.drive.refused = true
        assertTrue(new.restore.run())
        val entry = new.backend.put(QueueItem.NewMessage(inbound("m1")))
        new.push(entry)
        assertEquals(1, new.notifications.shown.size)
        assertFalse(new.state().restored)
        assertEquals(entry.number, new.last())

        old.drive.refused = false
        new.settle()
        assertEquals(1, new.notifications.shown.size)
        assertEquals(entry.number, new.last())
        assertTrue(new.state().restored)
        // The backup of the restore itself could not confirm: the queue starts over.
        assertTrue(new.backend.confirmed.all { it.number == 0L })
        assertEquals(Result.COMPLETE, new.backup.run())
        assertEquals(entry.number, new.backend.confirmed.last().number)
    }

    @Test
    fun `status and read marks that came before their message count after the restore`() = runBlocking {
        old.receive("m1")
        old.queue.accept(old.backend.put(QueueItem.NewMessage(outbound("o1", MessageStatus.SENT))))
        old.backup.run()

        val new = newPhone()
        new.push(new.backend.put(QueueItem.Read(listOf("m1"))))
        new.push(new.backend.put(QueueItem.NewStatus("o1", 1, MessageStatus.DELIVERED)))
        new.settle()
        val byId = new.thread().associateBy { it.id }
        assertEquals(ReadState.READ, byId.getValue("m1").read)
        assertEquals(MessageStatus.DELIVERED, byId.getValue("o1").status)
    }

    @Test
    fun `a call that goes on during the backup is whole again on the new phone`() = runBlocking {
        old.queue.accept(old.backend.put(started("c1")))
        assertEquals(Result.COMPLETE, old.backup.run())
        // Its start is not in the queue any more.
        assertTrue(old.backend.entries.isEmpty())
        old.backend.put(ended("c1"))

        val new = newPhone()
        // The end comes before the backup has been read.
        new.backend.onAdopt = { new.sync.run() }
        new.settle()
        val call = new.db.callDao().all().single()
        assertEquals(REMOTE to true, call.remoteNumber to call.missed)

        // The same on the phone that stays, whose next backup has both.
        assertTrue(old.sync.run())
        assertEquals(listOf("c1" to "ThisGuy"), old.notifications.missed)
        assertEquals(Result.COMPLETE, old.backup.run())
        val third = newPhone("third").apply { backend.others.clear() }
        third.settle()
        assertEquals(old.db.callDao().all(), third.db.callDao().all())
    }

    @Test
    fun `a page that was read before the restore does not skip what comes before it`() = runBlocking {
        old.queue.accept(old.backend.put(QueueItem.NewMessage(outbound("o1", MessageStatus.SENT))))
        old.backup.run()
        val new = newPhone()
        new.push(new.backend.put(QueueItem.NewStatus("o1", 1, MessageStatus.DELIVERED)))
        new.backend.put(QueueItem.NewMessage(inbound("m1")))
        new.backend.onRead = {
            new.backend.onRead = {}
            assertTrue(new.restore.run())
        }
        new.sync.run()
        assertEquals(0, new.last())
        assertTrue(new.sync.run())
        assertEquals(MessageStatus.DELIVERED, new.thread().single { it.id == "o1" }.status)
        assertEquals(new.backend.entries.last().number, new.last())
        assertTrue(new.notifications.notices.isEmpty())
    }

    @Test
    fun `stopped at any step, the next run finishes the job`() = runBlocking {
        val entry = old.receive("m1", MediaRef("image/png"))
        old.backend.putFile(entry, 0, "m1/0", "picture")
        old.sync.run()
        old.backup.run()
        val before = old.drive.stored.toMap()

        var failing = 1
        while (true) {
            old.drive.stored.clear()
            old.drive.stored.putAll(before)
            val new = newPhone("new$failing")
            var access = 0
            old.drive.onAccess = { if (++access == failing) throw IOException("no network") }
            val through = new.restore.run()
            old.drive.onAccess = {}
            new.settle()
            assertEquals("step $failing", listOf("m1"), new.thread().map { it.id })
            assertEquals("step $failing", Place.HERE, new.thread().single().attachments.single().place)
            assertEquals("picture", new.context.messageFile("m1", 0).readText())
            assertTrue(new.notifications.run { shown.isEmpty() && notices.isEmpty() })
            if (through) break
            failing++
        }
        // Two lists, two times the keys, the month; a list and two uploads; a list and the picture.
        assertEquals(11, failing)
    }

    @Test
    fun `pictures come from the backup, or from the queue if they are not in there yet`() = runBlocking {
        val photo = MediaRef("image/png")
        val first = old.receive("m1", photo)
        old.backend.putFile(first, 0, "m1/0", "first")
        old.sync.run()
        // The backend is still waited for, so these are neither in the backup nor confirmed.
        val second = old.receive("m2", photo)
        old.backup.run()
        old.backend.putFile(second, 0, "m2/0", "second")

        val new = newPhone()
        new.settle()
        assertEquals(listOf("first", "second"), listOf("m1", "m2").map { new.context.messageFile(it, 0).readText() })
        assertEquals(setOf(Place.HERE), new.thread().map { it.attachments.single().place }.toSet())

        // And if neither has it.
        val third = newPhone("third").apply { backend.others.clear() }
        old.drive.stored.values.removeAll { ".file." in it.file.name }
        third.settle()
        assertEquals(setOf(Place.GONE), third.thread().map { it.attachments.single().place }.toSet())
        assertFalse(Restore.isDue(third.db))
    }

    @Test
    fun `a phone with another key starts its own set, and says so once`() = runBlocking {
        old.receive("m1")
        old.backup.run()
        val before = old.drive.stored.toMap()

        val new = newPhone(key = newKey())
        new.settle()
        assertTrue(new.thread().isEmpty())
        assertTrue(new.backend.adopted.isEmpty())
        assertEquals(listOf(Notice.OTHER_BACKUP), new.notifications.notices)
        new.receive("m2")
        assertEquals(Result.COMPLETE, new.backup.run())
        assertTrue(new.restore.run())
        assertEquals(1, new.notifications.notices.size)
        before.forEach { (id, file) -> assertTrue(old.drive.stored[id] === file) }
        // With its passkey.
        assertEquals(before.size + 3, old.drive.stored.size)
    }

    @Test
    fun `a damaged file is skipped and told, the others count`() = runBlocking {
        old.receive("m1")
        old.backup.run()
        old.drive.add(old.cipher().monthName("d9", "2026-11"), ByteArray(50))
        old.drive.add(old.cipher().keysName("d9"), ByteArray(50))
        val new = newPhone()
        new.settle()
        assertEquals(listOf("m1"), new.thread().map { it.id })
        assertEquals(listOf(Notice.OTHER_BACKUP), new.notifications.notices)
        // What waits for it could not be read.
        assertEquals(listOf(old.identity.deviceId), new.backend.adopted)
    }

    @Test
    fun `without a key it waits, and what is here stays`() = runBlocking {
        old.receive("m1", MediaRef("image/png"))
        old.backup.run()
        val before = old.drive.stored.toMap()
        val new = newPhone(key = null)
        new.receive("m2")
        assertTrue(new.restore.run())
        assertEquals(before, old.drive.stored)
        assertFalse(new.state().restored)
        assertNull(new.key)
        assertEquals(BackupProblem.NoPasskey(locked = true), new.backup.problem.value)
        assertTrue(new.notifications.notices.isEmpty() && new.backend.confirmed.isEmpty())

        // The key is gone, but pictures are still to be fetched: they are not lost.
        new.restore.useKey(old.key!!)
        old.drive.onAccess = { if (it.contains(".file.")) throw IOException("no network") }
        old.drive.add(old.cipher().pictureName("m1", 0), old.cipher().seal(old.cipher().pictureName("m1", 0), ByteArray(1)))
        assertFalse(new.restore.run())
        old.drive.onAccess = {}
        new.identity.backupKey = null
        assertTrue(new.restore.run())
        assertEquals(Place.IN_BACKUP, new.thread().single { it.id == "m1" }.attachments.single().place)
    }

    /** Android has deleted the database; identity, keys and files are still there. */
    @Test
    fun `a new database on the same phone is filled again`() = runBlocking {
        old.receive("m1")
        old.backup.run()
        old.receive("m2")
        old.db.clearAllTables()
        old.db.stateDao().save(AppState("1", "thisguy@example.com", "ThisGuy", restored = false, lastBackup = 0))
        old.settle()
        assertEquals(listOf("m1", "m2"), old.thread().map { it.id })
        assertTrue(old.backend.adopted.isEmpty())
        assertEquals(Result.COMPLETE, old.backup.run())
        assertEquals(old.last(), old.backend.confirmed.last().number)
    }

    @Test
    fun `without a token it waits for the sign-in`() = runBlocking {
        val new = newPhone()
        new.identity.replace(new.identity.token.value!!, null)
        assertTrue(new.restore.run())
        assertFalse(new.state().restored)
        assertTrue(Restore.isDue(new.db))
    }
}
