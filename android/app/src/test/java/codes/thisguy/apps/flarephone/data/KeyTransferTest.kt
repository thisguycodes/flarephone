package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.Backup.Result
import codes.thisguy.apps.flarephone.data.KeyTransfer.Received
import codes.thisguy.apps.flarephone.data.KeyTransfer.Sent
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val DECEMBER = 1_798_000_000_000
private val FIVE_MINUTES = TimeUnit.MINUTES.toMillis(5)

@RunWith(RobolectricTestRunner::class)
class KeyTransferTest {
    private val drive = FakeDrive()
    private val passkeys = FakePasskeyProvider()
    private val phones = mutableListOf<TestPhone>()
    private val sender = phone("sender")

    @After
    fun tearDown() = phones.forEach { it.db.close() }

    /** Of the same user, by default with a key of its own. */
    private fun phone(name: String, key: ByteArray? = newKey(), restored: Boolean = false) =
        TestPhone(name = name, restored = restored, drive = drive, passkeys = passkeys, key = key).also { phones += it }

    private suspend fun TestPhone.receive(id: String, vararg media: MediaRef) =
        backend.put(QueueItem.NewMessage(inbound(id, id, *media, sentAt = DECEMBER))).also { assertTrue(queue.accept(it)) }

    private suspend fun TestPhone.settle() {
        assertTrue(restore.run())
        assertTrue(sync.run())
        assertTrue(state().restored)
    }

    private suspend fun TestPhone.ids() = thread().map { it.id }

    /** With a backup, and an entry that is not in it yet. */
    private suspend fun fillSender() {
        val entry = sender.receive("a1", MediaRef("image/png"))
        sender.backend.putFile(entry, 0, "a1/0", "picture a")
        sender.settle()
        assertEquals(Result.COMPLETE, sender.backup.run())
        sender.backend.put(QueueItem.NewMessage(inbound("a2", sentAt = DECEMBER)))
    }

    /** With a set of its own under its own key, told that there is another one. */
    private suspend fun receiver(name: String = "receiver"): TestPhone {
        val receiver = phone(name)
        receiver.settle()
        val entry = receiver.receive("b1", MediaRef("image/png"))
        receiver.backend.putFile(entry, 0, "b1/0", "picture b")
        receiver.settle()
        assertEquals(Result.COMPLETE, receiver.backup.run())
        assertEquals(listOf(Notice.OTHER_BACKUP), receiver.notifications.notices)
        receiver.backend.others[sender.identity.deviceId] = sender.backend
        return receiver
    }

    private val PairingCode.link get() = PairingCode.ADDRESS + digits + "000123"

    /** As the sender gets it. */
    private fun PairingCode.scanned() = PairingCode.parse(link)!!

    /** The receiver shows its code; it looks for an answer after [meanwhile]. */
    private suspend fun TestPhone.show(meanwhile: suspend (PairingCode) -> Unit): Received = coroutineScope {
        val visible = MutableStateFlow(false)
        val shown = CompletableDeferred<PairingCode?>()
        val result: Deferred<Received> = async(Dispatchers.IO) {
            keyTransfer.receive(visible, shown::complete).also { shown.complete(null) }
        }
        shown.await()?.let { meanwhile(it) }
        visible.value = true
        result.await()
    }

    private fun pairFiles() = drive.names.filter(PairingCode::isFile)

    // ---- The whole way ----------------------------------------------------------------------------

    @Test
    fun `the receiver gets the history, what waits, and keeps its own`() = runBlocking {
        fillSender()
        val receiver = receiver()
        val own = receiver.key!!
        val before = drive.stored.toMap()

        assertEquals(Received.DONE, receiver.show { assertEquals(Sent.DONE, sender.keyTransfer.send(it.scanned())) })
        assertArrayEquals(sender.key, receiver.key)
        assertEquals(1, receiver.restoreRequests)
        assertTrue(receiver.notifications.notices.isEmpty() && pairFiles().isEmpty())
        assertFalse(receiver.state().restored)

        receiver.settle()
        assertEquals(listOf("a1", "a2", "b1"), receiver.ids())
        assertEquals("picture a", receiver.context.messageFile("a1", 0).readText())
        assertEquals("picture b", receiver.context.messageFile("b1", 0).readText())
        assertEquals(listOf(sender.identity.deviceId), receiver.backend.adopted)
        assertTrue(receiver.notifications.notices.isEmpty())

        // Nothing is lost in Drive, and the receiver goes on under the new key.
        val (kept, gone) = before.entries.partition { (id, file) -> drive.stored[id] === file }
        assertTrue(kept.isNotEmpty())
        // It would lead to the old key only.
        assertTrue(PasskeyFile.isFor(gone.single().value.file.name, BackupCipher(own).id))
        assertTrue(BackupCipher(sender.key!!).keysName(receiver.identity.deviceId) in drive.names)
        assertEquals(Result.COMPLETE, receiver.backup.run())
        assertEquals(receiver.last(), receiver.backend.confirmed.last().number)
        assertNotEquals(own.toHexString(), receiver.key!!.toHexString())
    }

    @Test
    fun `a third phone with the key reads both sets`() = runBlocking {
        fillSender()
        val receiver = receiver()
        receiver.show { sender.keyTransfer.send(it.scanned()) }
        // The receiver has not made a backup under the new key: its picture is only under the old one.
        val third = phone("third", sender.key)
        third.settle()
        assertEquals(listOf("a1", "b1"), third.ids())
        assertEquals("picture b", third.context.messageFile("b1", 0).readText())
        assertTrue(third.notifications.notices.isEmpty())
        assertEquals(setOf(sender, receiver).map { it.identity.deviceId }.toSet(), third.backend.adopted.toSet())
    }

    @Test
    fun `keys that replaced each other are all found`() = runBlocking {
        fillSender()
        val receiver = receiver()
        receiver.show { sender.keyTransfer.send(it.scanned()) }
        // Then the sender's own key is replaced by that of yet another phone.
        val newest = phone("newest")
        newest.settle()
        newest.receive("c1")
        assertEquals(Result.COMPLETE, newest.backup.run())
        assertEquals(Received.DONE, sender.show { assertEquals(Sent.DONE, newest.keyTransfer.send(it.scanned())) })

        val last = phone("last", newest.key)
        last.settle()
        assertEquals(listOf("a1", "b1", "c1"), last.ids())
        assertTrue(last.notifications.notices.isEmpty())
    }

    @Test
    fun `a receiver without a key just gets this one`() = runBlocking {
        fillSender()
        val receiver = phone("receiver", key = null)
        assertTrue(receiver.restore.run())
        assertNull(receiver.key)
        assertEquals(BackupProblem.NoPasskey(locked = true), receiver.backup.problem.value)
        assertEquals(Received.DONE, receiver.show { sender.keyTransfer.send(it.scanned()) })
        assertArrayEquals(sender.key, receiver.key)
        assertTrue(drive.names.none { it.endsWith(".older") })
        // Before the restore, which can take long.
        assertNull(receiver.backup.problem.value)
        receiver.settle()
        assertEquals(listOf("a1"), receiver.ids())
    }

    /** Each of the two keys would be the older one of the other, and their phones would delete each other's passkeys. */
    @Test
    fun `a key that was replaced does not come back`() = runBlocking {
        fillSender()
        val receiver = receiver()
        val old = receiver.key!!
        receiver.show { sender.keyTransfer.send(it.scanned()) }
        receiver.settle()
        val stays = phone("stays", old)
        stays.settle()
        val before = drive.names.toSet()
        receiver.show { assertEquals(Sent.DONE, stays.keyTransfer.send(it.scanned())) }
        assertArrayEquals(sender.key, receiver.key)
        assertTrue(receiver.state().restored)
        assertEquals(before, drive.names.toSet())
    }

    @Test
    fun `the same key changes nothing`() = runBlocking {
        fillSender()
        val receiver = phone("receiver", sender.key)
        receiver.settle()
        drive.written.clear()
        assertEquals(Received.DONE, receiver.show { sender.keyTransfer.send(it.scanned()) })
        assertTrue(receiver.state().restored)
        assertTrue(drive.written.all(PairingCode::isFile))
    }

    // ---- Interrupted -------------------------------------------------------------------------------

    @Test
    fun `whichever access fails, there is always a key, and the next code works`() = runBlocking {
        fillSender()
        val before = drive.stored.toMap()
        val outcomes = mutableListOf<Received>()
        var failing = 1
        while (true) {
            drive.stored.clear()
            drive.stored.putAll(before)
            val receiver = receiver("receiver$failing")
            val own = receiver.key!!
            var access = 0
            val step: suspend (String) -> Unit = { if (++access == failing) throw IOException("stopped") }
            var sending = false
            drive.onAccess = { if (!sending) step(it) }
            outcomes += receiver.show {
                sending = true
                assertEquals(Sent.DONE, sender.keyTransfer.send(it.scanned()))
                sending = false
            }
            val through = access < failing
            drive.onAccess = {}

            val key = receiver.key!!
            assertTrue("step $failing", key.contentEquals(own) || key.contentEquals(sender.key))
            receiver.settle()
            assertTrue("step $failing", "b1" in receiver.ids())

            assertEquals("step $failing", Received.DONE, receiver.show { sender.keyTransfer.send(it.scanned()) })
            receiver.settle()
            assertEquals("step $failing", listOf("a1", "a2", "b1"), receiver.ids())
            assertEquals("picture a", receiver.context.messageFile("a1", 0).readText())
            assertTrue("step $failing", receiver.notifications.notices.isEmpty() && pairFiles().isEmpty())
            if (through) break
            failing++
        }
        assertEquals(
            listOf(
                Received.NO_CONNECTION, Received.NO_CONNECTION, // the list, the public key
                Received.DONE, // looks again for the answer
                Received.NOT_SAVED, Received.NOT_SAVED, // the older keys there, the old key into Drive
                Received.DONE, Received.DONE, Received.DONE, // the bar, deleting the file; nothing
            ),
            outcomes,
        )
    }

    @Test
    fun `a backup or restore in progress does not bring the old key back`() = runBlocking {
        fillSender()
        for (restoring in listOf(false, true)) {
            val receiver = receiver("receiver $restoring")
            receiver.receive("b2")
            if (restoring) receiver.db.stateDao().setNotRestored()
            val key = sender.key!!
            val started = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            drive.onAccess = {
                started.complete(Unit)
                goOn.await()
            }
            coroutineScope {
                val running = async(Dispatchers.IO) { if (restoring) receiver.restore.run() else receiver.backup.run() }
                started.await()
                val change = async(Dispatchers.IO) { receiver.restore.useKey(key) }
                delay(100)
                assertFalse(change.isCompleted)
                goOn.complete(Unit)
                running.await()
                change.await()
            }
            drive.onAccess = {}
            assertArrayEquals(key, receiver.key)
            receiver.settle()
            assertEquals(listOf("a1", "a2", "b1", "b2"), receiver.ids())
        }
    }

    // ---- The code ----------------------------------------------------------------------------------

    @Test
    fun `an expired code is deleted, and the next one replaces what is left`() = runBlocking {
        fillSender()
        val receiver = receiver()
        drive.add("pair.left", ByteArray(1))
        lateinit var old: PairingCode
        val outcome = receiver.show {
            old = it
            assertEquals(listOf(it.fileName), pairFiles())
            receiver.uptime += FIVE_MINUTES
            // Too late for the receiver, which the sender cannot know.
            assertEquals(Sent.DONE, sender.keyTransfer.send(it.scanned()))
        }
        assertEquals(Received.EXPIRED, outcome)
        assertTrue(pairFiles().isEmpty())
        assertTrue(receiver.state().restored)
        assertEquals(0, receiver.restoreRequests)
        assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(old.scanned()))
    }

    @Test
    fun `a code nobody looks at expires, too`() = runBlocking {
        val receiver = phone("receiver")
        // All but the last moment of the five minutes passes at once.
        var looks = 0
        val clock = { if (looks++ == 0) 0 else FIVE_MINUTES - 50 }
        val transfer = KeyTransfer(receiver.identity, drive, receiver.backup, receiver.restore, requestRestore = {}, clock)
        assertEquals(Received.EXPIRED, withTimeout(10_000) { transfer.receive(MutableStateFlow(false)) {} })
        assertTrue(pairFiles().isEmpty())
    }

    @Test
    fun `an older code that somebody else deletes at the same time does not matter`() = runBlocking {
        fillSender()
        val left = drive.add("pair.left", ByteArray(1))
        drive.onAccess = { if (it == "delete pair.left") drive.stored.remove(left) }
        assertEquals(Received.DONE, phone("receiver").show { assertEquals(Sent.DONE, sender.keyTransfer.send(it.scanned())) })
        assertTrue(pairFiles().isEmpty())
    }

    @Test
    fun `leaving the screen makes the code useless`() = runBlocking {
        val receiver = phone("receiver", key = null)
        val shown = CompletableDeferred<PairingCode>()
        val job = async(Dispatchers.IO) { receiver.keyTransfer.receive(flowOf(true), shown::complete) }
        shown.await()
        assertEquals(1, pairFiles().size)
        job.cancelAndJoin()
        assertTrue(pairFiles().isEmpty())
        assertNull(receiver.key)
    }

    @Test
    fun `it goes on waiting while there is no answer, also without a network`() = runBlocking {
        fillSender()
        val receiver = phone("receiver")
        var reads = 0
        var code: PairingCode? = null
        drive.onAccess = {
            if (it.startsWith("read pair.")) when (++reads) {
                1 -> throw IOException("no network")
                // The answer comes after this look.
                3 -> assertEquals(Sent.DONE, sender.keyTransfer.send(code!!.scanned()))
            }
        }
        assertEquals(Received.DONE, receiver.keyTransfer.receive(flowOf(true)) { code = it })
        assertArrayEquals(sender.key, receiver.key)
    }

    @Test
    fun `a code works once`() = runBlocking {
        fillSender()
        val receiver = receiver()
        receiver.show {
            assertEquals(Sent.DONE, sender.keyTransfer.send(it.scanned()))
            assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(it.scanned()))
        }
        assertArrayEquals(sender.key, receiver.key)
    }

    @Test
    fun `the link has one form`() {
        val code = PairingCode(ByteArray(1_216))
        assertEquals(78, code.digits.length)
        val link = PairingCode.ADDRESS + code.digits
        for (good in listOf(link, link + "0", link + "9".repeat(501))) {
            val parsed = PairingCode.parse(good)!!
            assertEquals(code.fileName to code.purpose, parsed.fileName to parsed.purpose)
        }
        // Leading zeros count.
        val zeros = PairingCode.parse(PairingCode.ADDRESS + "0".repeat(77) + "1")!!
        assertEquals("pair." + "0".repeat(32), zeros.fileName)
        assertEquals("flarephone/backup-key/1/" + "0".repeat(31) + "1", zeros.purpose)
        assertEquals("0".repeat(77) + "1", zeros.digits)

        val largest = (1.toBigInteger().shiftLeft(256) - 1.toBigInteger()).toString()
        assertNotNull(PairingCode.parse(PairingCode.ADDRESS + largest))
        val tooLarge = 1.toBigInteger().shiftLeft(256).toString()
        for (bad in listOf(
            "", "https://example.com", link.replace("https", "http"), link.replace(".app", ".example"), link.replace("/pair", "/pairs"), " $link", "$link\n",
            link.dropLast(1), link + "a", link.dropLast(1) + "٣", PairingCode.ADDRESS + tooLarge, link.replace("#", "?"),
        )) {
            assertNull(bad, PairingCode.parse(bad))
        }
    }

    // ---- Refused -----------------------------------------------------------------------------------

    @Test
    fun `another public key in the file gets nothing`() = runBlocking {
        fillSender()
        phone("receiver").show { code ->
            val id = drive.stored.values.single { it.file.name == code.fileName }.file.id
            val foreign = Base64.getDecoder().decode(SealingKey.generate().publicKey)
            drive.write(id, code.fileName, "", foreign)
            drive.written.clear()
            assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(code.scanned()))
            assertTrue(drive.written.isEmpty())
        }
        // The hash fits, but it is not a key.
        val code = PairingCode(ByteArray(7))
        drive.add(code.fileName, ByteArray(7))
        assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(code.scanned()))
    }

    @Test
    fun `an answer without the secret, of another length or damaged is refused`() = runBlocking {
        val receiver = phone("receiver", ByteArray(32) { 1 }, restored = true)
        val publicKey = { code: PairingCode ->
            Base64.getEncoder().encodeToString(drive.stored.values.single { it.file.name == code.fileName }.content)
        }
        val answers = listOf<(PairingCode) -> ByteArray>(
            { Sealing.seal(publicKey(it), ByteArray(32), "flarephone/backup-key/1/") },
            { Sealing.seal(publicKey(it), ByteArray(32), PairingCode(ByteArray(1)).purpose) },
            { Sealing.seal(publicKey(it), ByteArray(31), it.purpose) },
            { Sealing.seal(publicKey(it), ByteArray(32), it.purpose).also { sealed -> sealed[1_130]++ } },
            { ByteArray(0) },
        )
        for (answer in answers) {
            val outcome = receiver.show { code ->
                val id = drive.stored.values.single { it.file.name == code.fileName }.file.id
                drive.write(id, code.fileName, "", answer(code))
            }
            assertEquals(Received.WRONG_REPLY, outcome)
            assertArrayEquals(ByteArray(32) { 1 }, receiver.key)
            assertTrue(receiver.state().restored && drive.backups.isEmpty())
            assertEquals(0, receiver.restoreRequests)
        }
    }

    @Test
    fun `the sender says what is missing`() = runBlocking {
        val code = PairingCode(ByteArray(1))
        drive.onAccess = { error("Drive was used") }
        assertEquals(Sent.NO_KEY, phone("without", key = null).keyTransfer.send(code.scanned()))
        drive.onAccess = {}
        assertEquals(Sent.NOT_IN_BACKUP, sender.keyTransfer.send(code.scanned()))
        fillSender()
        // Also what a code of another account looks like.
        assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(code.scanned()))
        drive.onAccess = { throw IOException("no network") }
        assertEquals(Sent.NO_CONNECTION, sender.keyTransfer.send(code.scanned()))
        drive.refused = true
        assertEquals(Sent.NOT_ALLOWED, sender.keyTransfer.send(code.scanned()))
        assertEquals(Received.NOT_ALLOWED, phone("receiver").show { error("no code without Drive") })
    }

    @Test
    fun `two accounts do not meet`() = runBlocking {
        fillSender()
        val stranger = TestPhone(name = "stranger", restored = false, key = null).also { phones += it }
        val outcome = stranger.show {
            assertEquals(Sent.NOT_VALID, sender.keyTransfer.send(it.scanned()))
            stranger.uptime += FIVE_MINUTES
        }
        assertEquals(Received.EXPIRED, outcome)
        assertNull(stranger.key)
    }

    @Test
    fun `a waiting code is no backup that cannot be opened`() = runBlocking {
        drive.add("pair.0", ByteArray(1_216))
        val new = phone("new")
        new.settle()
        assertTrue(new.notifications.notices.isEmpty())
    }
}
