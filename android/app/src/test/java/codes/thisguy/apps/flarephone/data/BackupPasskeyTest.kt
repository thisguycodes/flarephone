package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.PasskeyException
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.data.Backup.Result
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val DECEMBER = 1_798_000_000_000

@RunWith(RobolectricTestRunner::class)
class BackupPasskeyTest {
    private val drive = FakeDrive()
    private val passkeys = FakePasskeyProvider()
    private val phones = mutableListOf<TestPhone>()

    @After
    fun tearDown() = phones.forEach { it.db.close() }

    private fun phone(name: String, restored: Boolean = false, key: ByteArray? = null) =
        TestPhone(name = name, restored = restored, drive = drive, passkeys = passkeys, key = key).also { phones += it }

    private suspend fun TestPhone.receive(id: String) =
        assertTrue(queue.accept(backend.put(QueueItem.NewMessage(inbound(id, sentAt = DECEMBER)))))

    private suspend fun TestPhone.protect(task: PasskeyTask = PasskeyTask.PROTECT) = backupPasskey.protect(context, task)

    private suspend fun TestPhone.ids() = thread().map { it.id }

    @Test
    fun `the first phone makes a key and its passkey, the next one unlocks it`() = runBlocking {
        val first = phone("first")
        first.protect()
        val passkey = passkeys.ids.single()
        assertEquals(listOf(null, listOf(passkey)), passkeys.asked)
        // With the time, to tell it from others.
        assertTrue(Regex("""thisguy@example\.com \(\d{4}-\d\d-\d\d \d\d:\d\d\)""").matches(passkeys.userNames.single()))
        assertEquals(listOf(PasskeyFile.name(BackupCipher(first.key!!).id, passkey)), drive.names)
        assertNull(first.backup.problem.value)
        assertEquals(1, first.restoreRequests)
        assertTrue(first.restore.run())
        first.receive("m1")
        assertEquals(Result.COMPLETE, first.backup.run())
        assertEquals(first.last(), first.backend.confirmed.last().number)

        val second = phone("second")
        assertTrue(second.restore.run())
        assertEquals(BackupProblem.NoPasskey(locked = true), second.backup.problem.value)
        second.protect()
        assertArrayEquals(first.key, second.key)
        assertEquals(1, passkeys.ids.size)
        assertNull(second.backup.problem.value)
        assertTrue(second.restore.run())
        assertEquals(listOf("m1"), second.ids())
        assertTrue(second.notifications.notices.isEmpty())
    }

    /** As after the update from a version without passkeys. */
    @Test
    fun `a phone that was restored before keeps what it has, and nothing in Drive is overwritten with less`() = runBlocking {
        val phone = phone("phone", key = newKey())
        phone.receive("m1")
        assertTrue(phone.restore.run())
        assertTrue(phone.sync.run())
        val key = phone.key
        val state = phone.state()
        phone.db.clearAllTables()
        phone.db.stateDao().save(state)
        phone.identity.backupKey = null
        phone.receive("m2")
        assertEquals(Result.OBSTACLE, phone.backup.run())

        phone.protect()
        assertArrayEquals(key, phone.key)
        // Its own month file has more than the database.
        assertEquals(Result.FAILED, phone.backup.run())
        assertTrue(phone.restore.run())
        assertEquals(listOf("m1", "m2"), phone.ids())
        assertEquals(Result.COMPLETE, phone.backup.run())

        val empty = TestPhone(name = "empty", key = null).also { phones += it }
        empty.receive("m3")
        empty.protect()
        assertTrue(empty.restore.run())
        assertEquals(listOf("m3"), empty.ids())
        assertEquals(1, empty.drive.names.count { it.endsWith("2026-12") })
    }

    @Test
    fun `a key without a passkey gets one and stays the same`() = runBlocking {
        val phone = phone("phone", restored = true, key = newKey())
        val key = phone.key
        drive.stored.clear()
        phone.protect()
        assertArrayEquals(key, phone.key)
        assertTrue(phone.state().restored)
        assertTrue(PasskeyFile.isFor(drive.names.single(), BackupCipher(key!!).id))
        assertEquals(Result.COMPLETE, phone.backup.run())

        // Nothing is left to ask.
        passkeys.asked.clear()
        phone.protect()
        assertTrue(passkeys.asked.isEmpty())
    }

    @Test
    fun `whatever fails, there is no key without its passkey, and trying again works`() = runBlocking {
        val phone = phone("phone")
        for (failing in listOf<(Boolean) -> Unit>(
            { on -> passkeys.onAsk = { if (on && it == null) throw PasskeyException("closed") } },
            { on -> passkeys.onAsk = { if (on && it != null) throw PasskeyException(null) } },
            { on -> drive.onAccess = { if (on && it.startsWith("write")) throw IOException("no network") } },
        )) {
            failing(true)
            assertThrows(IOException::class.java) { runBlocking { phone.protect() } }
            assertNull(phone.key)
            assertTrue(drive.stored.isEmpty())
            assertFalse(phone.state().restored)
            assertEquals(0, phone.restoreRequests)
            assertEquals(BackupProblem.NoPasskey(locked = false), phone.backup.problem.value)
            failing(false)
        }
        phone.protect()
        assertEquals(1, drive.stored.size)
    }

    @Test
    fun `a passkey that is gone or does not fit leaves everything as it is`() = runBlocking {
        phone("old", key = newKey())
        val before = drive.stored.toMap()
        val new = phone("new")
        passkeys.onAsk = { throw PasskeyException("closed") }
        assertThrows(PasskeyException::class.java) { runBlocking { new.protect() } }
        passkeys.onAsk = {}

        drive.stored.keys.first().let { id -> drive.stored[id] = FakeDrive.Stored(before.getValue(id).file, ByteArray(60) { 1 }) }
        assertThrows(GeneralSecurityException::class.java) { runBlocking { new.protect() } }
        assertNull(new.key)
        assertEquals(BackupProblem.NoPasskey(locked = true), new.backup.problem.value)
    }

    @Test
    fun `of several passkeys the chosen one opens its own key`() = runBlocking {
        phone("a", key = newKey())
        val second = phone("b", key = newKey())
        val new = phone("new")
        passkeys.choice = { it.last() }
        new.protect()
        assertEquals(passkeys.ids, passkeys.asked.single())
        assertArrayEquals(second.key, new.key)
    }

    @Test
    fun `starting over leaves the old backup alone, and the old key can still come`() = runBlocking {
        val old = phone("old", key = newKey())
        old.receive("m1")
        assertTrue(old.restore.run())
        val before = drive.stored.toMap()

        val new = phone("new")
        new.protect(PasskeyTask.START_OVER)
        assertNotEquals(old.key!!.toHexString(), new.key!!.toHexString())
        assertTrue(new.restore.run())
        assertEquals(listOf(Notice.OTHER_BACKUP), new.notifications.notices)
        new.receive("m2")
        assertEquals(Result.COMPLETE, new.backup.run())
        before.forEach { (id, file) -> assertTrue(drive.stored[id] === file) }

        new.restore.useKey(old.key!!)
        assertTrue(new.restore.run())
        assertEquals(listOf("m1", "m2"), new.ids())
        // Only the passkey that leads to everything is left.
        assertTrue(PasskeyFile.isFor(drive.passkeyFiles.single(), BackupCipher(old.key!!).id))
    }

    @Test
    fun `on one phone, the passkey of the old backup brings both together`() = runBlocking {
        val old = phone("old", key = newKey())
        old.receive("m1")
        assertTrue(old.restore.run())
        val new = phone("new")
        new.protect(PasskeyTask.START_OVER)
        assertTrue(new.restore.run())
        new.receive("m2")
        assertEquals(Result.COMPLETE, new.backup.run())
        val own = new.key!!

        passkeys.asked.clear()
        new.protect(PasskeyTask.OPEN_OTHER)
        // Not for the one that this phone has anyway.
        assertEquals(listOf(passkeys.ids.take(1)), passkeys.asked)
        assertArrayEquals(old.key, new.key)
        assertTrue(new.notifications.notices.isEmpty())
        assertTrue(new.restore.run())
        assertEquals(listOf("m1", "m2"), new.ids())
        assertTrue(PasskeyFile.isFor(drive.passkeyFiles.single(), BackupCipher(old.key!!).id))

        // And for good: the next phone finds all of it.
        val third = phone("third")
        third.protect()
        assertTrue(third.restore.run())
        assertEquals(listOf("m1", "m2"), third.ids())
        assertNotEquals(own.toHexString(), third.key!!.toHexString())
    }

    @Test
    fun `without another backup there is nothing to open`() = runBlocking {
        val phone = phone("phone", restored = true, key = newKey())
        val key = phone.key
        assertThrows(NoOtherBackupException::class.java) { runBlocking { phone.protect(PasskeyTask.OPEN_OTHER) } }
        assertArrayEquals(key, phone.key)
        assertTrue(passkeys.asked.isEmpty())
    }

    /** Two phones with one key, of which one has got another since. */
    private suspend fun replaced(): Pair<TestPhone, TestPhone> {
        val stays = phone("stays", key = newKey())
        assertTrue(stays.restore.run())
        val other = phone("other", key = stays.key)
        assertTrue(other.restore.run())
        val newest = phone("newest", key = newKey())
        other.restore.useKey(newest.key!!)
        assertTrue(other.restore.run())
        stays.receive("m1")
        assertEquals(Result.OBSTACLE, stays.backup.run())
        assertEquals(BackupProblem.KeyReplaced, stays.backup.problem.value)
        return stays to other
    }

    @Test
    fun `a phone whose key was replaced makes no passkey for it, and the one of the new key helps`() = runBlocking {
        val (stays, other) = replaced()
        val before = drive.names
        passkeys.asked.clear()
        stays.protect()
        assertTrue(passkeys.asked.isEmpty())
        assertEquals(before, drive.names)
        assertEquals(BackupProblem.KeyReplaced, stays.backup.problem.value)

        stays.protect(PasskeyTask.OPEN_OTHER)
        assertArrayEquals(other.key, stays.key)
        assertNull(stays.backup.problem.value)
        assertTrue(stays.restore.run())
        assertEquals(listOf("m1"), stays.ids())
        for (phone in listOf(other, stays, other)) assertEquals(Result.COMPLETE, phone.backup.run())
    }

    @Test
    fun `a phone whose key was replaced can also start over, and loses nothing`() = runBlocking {
        val (stays, _) = replaced()
        val old = stays.key!!
        stays.protect(PasskeyTask.START_OVER)
        assertNotEquals(old.toHexString(), stays.key!!.toHexString())
        assertTrue(stays.restore.run())
        assertNull(stays.backup.problem.value)
        assertEquals(listOf("m1"), stays.ids())
        assertTrue(BackupCipher(stays.key!!).olderKeyName(BackupCipher(old)) in drive.names)
    }

    @Test
    fun `before a sign-out the passkey has to open the key of this phone`() = runBlocking {
        phone("other", key = newKey())
        val phone = phone("phone", key = newKey())
        assertTrue(phone.backupPasskey.opens(phone.context))
        assertEquals(listOf(passkeys.ids.takeLast(1)), passkeys.asked)

        passkeys.onAsk = { throw PasskeyException("closed") }
        assertFalse(phone.backupPasskey.opens(phone.context))
        passkeys.onAsk = {}
        drive.onAccess = { throw IOException("no network") }
        assertFalse(phone.backupPasskey.opens(phone.context))
        drive.onAccess = {}
        // Deleted in the password manager.
        passkeys.forgetAll()
        assertFalse(phone.backupPasskey.opens(phone.context))
        drive.stored.clear()
        assertFalse(phone.backupPasskey.opens(phone.context))
    }
}
