package codes.thisguy.apps.flarephone.data

import android.app.PendingIntent
import android.content.Intent
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.Attachment.Place
import codes.thisguy.apps.flarephone.data.Backup.Result
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val NOVEMBER = 1_795_000_000_000
private const val DECEMBER = 1_798_000_000_000

@RunWith(RobolectricTestRunner::class)
class BackupTest {
    private val phone = TestPhone()
    private val backend = phone.backend
    private val drive = phone.drive
    private val keys = phone.keys

    @After
    fun tearDown() = phone.db.close()

    private suspend fun receive(id: String, sentAt: Long, vararg media: MediaRef) =
        backend.put(QueueItem.NewMessage(inbound(id, id, *media, sentAt = sentAt))).also { assertTrue(phone.queue.accept(it)) }

    private suspend fun backUp() = phone.backup.run()

    private fun month(name: String) = phone.cipher().monthName(phone.identity.deviceId, name)
    private val keysName get() = phone.cipher().keysName(phone.identity.deviceId)

    private inline fun <reified T> content(name: String): T {
        val sealed = drive.stored.values.single { it.file.name == name }.content
        return BackendJson.decodeFromString(phone.cipher().open(name, sealed).decodeToString())
    }

    // ---- What is uploaded -----------------------------------------------------------------------

    @Test
    fun `everything is uploaded once, then only the month that has changed`() = runBlocking {
        receive("m1", NOVEMBER)
        val last = receive("m2", DECEMBER)
        assertEquals(Result.COMPLETE, backUp())
        assertEquals(setOf(keysName, month("2026-11"), month("2026-12")), drive.names.toSet())
        assertEquals("m1", content<BackedUpMonth>(month("2026-11")).messages.single().message.id)
        assertEquals(listOf(last.number), backend.confirmed.map { it.number })
        assertEquals(1_000L to last.number, phone.state().let { it.lastBackup to it.confirmed })

        drive.written.clear()
        assertEquals(Result.COMPLETE, backUp())
        assertEquals(emptyList<String>(), drive.written)

        receive("m3", DECEMBER)
        phone.messages.markRead(THREAD)
        backUp()
        // Also the read mark counts.
        assertEquals(setOf(month("2026-11"), month("2026-12")), drive.written.toSet())
        assertEquals(3, drive.stored.size)

        drive.written.clear()
        drive.stored.clear()
        backUp()
        assertEquals(3, drive.written.size)
    }

    @Test
    fun `of two files with one name the newest counts`() = runBlocking {
        receive("m1", DECEMBER)
        backUp()
        val name = month("2026-12")
        val good = drive.stored.values.single { it.file.name == name }
        val second = drive.add(name, ByteArray(9), mac = "other")
        drive.written.clear()
        backUp()
        assertEquals(listOf(name), drive.written)
        assertEquals(good.file.mac, drive.stored.getValue(second).file.mac)
        assertEquals(2, drive.names.count { it == name })
    }

    @Test
    fun `a text still to be sent is not sent in the backup, one attempt earlier`() = runBlocking {
        phone.messages.send(THREAD, "hello", emptyList())
        backUp()
        val saved = content<BackedUpMonth>(month("1970-01")).messages.single()
        assertEquals(MessageStatus.FAILED to 0, saved.message.status to saved.message.attempt)
        assertEquals(MessageStatus.QUEUED, phone.thread().single().status)
    }

    // ---- The key ----------------------------------------------------------------------------------

    @Test
    fun `without a screen lock nothing is stored, and the bar says so`() = runBlocking {
        keys.locked = false
        receive("m1", DECEMBER)
        assertEquals(Result.OBSTACLE, backUp())
        assertNull(keys.key)
        assertTrue(drive.stored.isEmpty() && backend.confirmed.isEmpty())
        assertEquals(BackupProblem.NoScreenLock, phone.backup.problem.value)

        keys.locked = true
        assertEquals(Result.COMPLETE, backUp())
        assertNull(phone.backup.problem.value)
        assertTrue(keys.inCloud)
    }

    @Test
    fun `when the lock goes, the key leaves the cloud but not the phone`() = runBlocking {
        backUp()
        val key = keys.key!!
        keys.locked = false
        receive("m1", DECEMBER)
        drive.written.clear()
        assertEquals(Result.OBSTACLE, backUp())
        assertFalse(keys.inCloud)
        assertEquals(emptyList<String>(), drive.written)

        keys.locked = true
        backUp()
        assertArrayEquals(key, keys.key)
        assertTrue(keys.inCloud)
        assertEquals(listOf(month("2026-12")), drive.written)
    }

    @Test
    fun `a lock that goes or comes back asks for a run, once`() = runBlocking {
        backUp()
        assertFalse(phone.backup.check())
        keys.locked = false
        assertTrue(phone.backup.check())
        assertFalse(phone.backup.check())
        keys.locked = true
        assertTrue(phone.backup.check())
        assertFalse(phone.backup.check())
    }

    @Test
    fun `a Block Store that fails is not an empty one`() = runBlocking {
        backUp()
        val key = keys.key!!
        keys.broken = true
        assertEquals(Result.FAILED, backUp())
        keys.broken = false
        assertArrayEquals(key, keys.key)
        assertEquals(Result.COMPLETE, backUp())
    }

    @Test
    fun `a lost key starts a new set beside the old one`() = runBlocking {
        receive("m1", DECEMBER)
        backUp()
        val old = drive.stored.toMap()
        keys.key = null
        drive.written.clear()
        assertEquals(Result.COMPLETE, backUp())
        assertEquals(setOf(keysName, month("2026-12")), drive.written.toSet())
        assertEquals(4, drive.stored.size)
        old.forEach { (id, file) -> assertTrue(drive.stored[id] === file) }
    }

    // ---- Confirming --------------------------------------------------------------------------------

    @Test
    fun `nothing is confirmed before everything is uploaded, whatever fails`() = runBlocking {
        val photo = MediaRef("image/png")
        val entry = receive("m1", DECEMBER, photo)
        backend.putFile(entry, 0, "m1/0", "picture")
        assertTrue(phone.sync.run())
        // Each access in turn fails; the last run is through.
        for (failing in 1..5) {
            var access = 0
            drive.onAccess = { if (++access == failing) throw IOException("no network") }
            drive.stored.clear()
            val result = backUp()
            assertEquals(if (failing <= 4) Result.FAILED else Result.COMPLETE, result)
            assertEquals(failing == 5, backend.confirmed.isNotEmpty())
        }
        drive.onAccess = {}
        assertEquals("picture", phone.cipher().let { it.open(it.pictureName("m1", 0), drive.stored.values.single { s -> ".file." in s.file.name }.content) }.decodeToString())
    }

    @Test
    fun `a text whose picture is not here is not confirmed, and none after it`() = runBlocking {
        val first = receive("m1", DECEMBER)
        val second = receive("m2", DECEMBER, MediaRef("image/png"))
        receive("m3", DECEMBER)
        backend.putFile(second, 0, "m2/0", "picture")
        assertEquals(Result.COMPLETE, backUp())
        assertEquals(second.number - 1, backend.confirmed.single().number)
        assertTrue(first.number < second.number && Backup.isDue(phone.state(), now = 0))

        // Fetched during a backup: this one does not have it yet.
        drive.onAccess = { if (it == "list") phone.sync.run() }
        backUp()
        assertEquals(second.number - 1, backend.confirmed.last().number)
        drive.onAccess = {}
        backUp()
        assertEquals(phone.last(), backend.confirmed.last().number)
    }

    @Test
    fun `a backup is complete without the backend, too`() = runBlocking {
        receive("m1", DECEMBER)
        backend.onConfirm = { throw FakeBackend.unauthorized() }
        assertEquals(Result.COMPLETE, backUp())
        assertEquals(0, phone.state().confirmed)
        assertTrue(Backup.isDue(phone.state(), now = 1_000))
        assertFalse(Backup.isDue(phone.state().copy(confirmed = phone.last()), now = 1_000))
        assertTrue(Backup.isDue(phone.state().copy(confirmed = phone.last()), now = 1_001 + TimeUnit.DAYS.toMillis(1)))
    }

    @Test
    fun `before the restore there is no backup`() = runBlocking {
        val new = TestPhone(name = "new", restored = false)
        assertEquals(Result.FAILED, new.backup.run())
        assertTrue(new.drive.stored.isEmpty())
        new.db.close()
    }

    // ---- Rotation -----------------------------------------------------------------------------------

    @Test
    fun `the backend gets a new key only once it is in the backup, whatever fails`() = runBlocking {
        val old = phone.identity.publicKey
        val adopted = SealingKey.generate()
        phone.identity.addOlderKeys(listOf(adopted))
        receive("m1", DECEMBER)
        backUp()

        receive("m2", DECEMBER)
        backend.rotateDue = true
        // Fails after the new pair was made: the old one stays in use.
        drive.onAccess = { if (phone.identity.keys.last().publicKey != old && it == "write $keysName") throw IOException("no network") }
        assertEquals(Result.FAILED, backUp())
        assertEquals(old, phone.identity.publicKey)
        assertEquals(2, phone.identity.keys.size)
        assertNull(phone.identity.key(adopted.id))
        assertTrue(backend.confirmed.all { it.publicKey == old })

        drive.onAccess = {}
        assertEquals(Result.COMPLETE, backUp())
        val new = phone.identity.publicKey
        assertEquals(phone.identity.keys.last().publicKey, new)
        assertEquals(new, backend.confirmed.last().publicKey)
        assertEquals(phone.identity.keys.map { it.id }, content<List<SealingKey>>(keysName).map { it.id })
        // Both work, for what is on its way.
        assertNotNull(phone.identity.key(Sealing.keyId(old)))
    }

    @Test
    fun `keys do not change while something waits that may need them`() = runBlocking {
        val adopted = SealingKey.generate()
        phone.identity.addOlderKeys(listOf(adopted))
        receive("m1", DECEMBER)
        backend.put(QueueItem.NewMessage(inbound("m2", sentAt = DECEMBER)), adopted.publicKey)
        backend.rotateDue = true
        backUp()
        assertNotNull(phone.identity.key(adopted.id))

        assertTrue(phone.sync.run())
        backend.rotateDue = true
        backUp()
        assertNull(phone.identity.key(adopted.id))
        assertEquals(listOf("m1", "m2"), phone.thread().map { it.id })
        assertTrue(phone.notifications.notices.isEmpty())
        assertEquals(2, backend.confirmed.takeLast(2).map { it.publicKey }.distinct().size)
    }

    // ---- The bar -----------------------------------------------------------------------------------

    @Test
    fun `a refusing Drive shows at once, lost time after four days, and texts still arrive`() = runBlocking {
        backUp()
        assertNull(phone.backup.problem.value)
        drive.refused = true
        drive.question = PendingIntent.getActivity(phone.context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        assertEquals(Result.OBSTACLE, backUp())
        assertEquals(BackupProblem.DriveNotAllowed, phone.backup.problem.value)
        receive("m1", DECEMBER)
        assertEquals(1, phone.notifications.shown.size)

        drive.refused = false
        drive.question = null
        phone.backup.check()
        assertNull(phone.backup.problem.value)

        phone.time += TimeUnit.DAYS.toMillis(4) + 1
        phone.backup.check()
        assertEquals(BackupProblem.Overdue(1_000), phone.backup.problem.value)
        backUp()
        assertNull(phone.backup.problem.value)
    }
}
