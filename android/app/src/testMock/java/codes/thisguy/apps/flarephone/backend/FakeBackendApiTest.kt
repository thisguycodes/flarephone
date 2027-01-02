package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.data.decrypt
import codes.thisguy.apps.flarephone.data.encryptTo
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FakeBackendApiTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = SealingKey.generate()
    private val contentKey = SealingKey.generate()
    private var now = 1_000_000L

    private fun backend(scope: CoroutineScope) = FakeBackendApi(scope, { error("no media") }, folder.root) { now }

    /** The number of the last entry at the sign-in. */
    private var last = 0L

    /** With the lines read and confirmed. */
    private suspend fun FakeBackendApi.signIn(deviceId: String = "d1"): String {
        val token = login(LoginRequest("id-token", deviceId, key.publicKey, contentKey.publicKey)).token
        last = read().entries.last().number
        confirmQueue(ConfirmRequest(last, key.publicKey, contentKey.publicKey))
        return token
    }

    private suspend fun FakeBackendApi.read(after: Long = 0) = readQueue(QueueRequest(after, key.publicKey, contentKey.publicKey))

    private suspend fun FakeBackendApi.send(id: String, attempt: Int, to: String = "+12025550123", vararg files: MessageFile) =
        sendMessage(id, SendMessageRequest("line-1", listOf(to), "hi", attempt), files.toList())

    private fun QueueEntry.open(): QueueItem {
        assertEquals(key.id, keyId)
        return BackendJson.decodeFromString(key.open(Base64.getDecoder().decode(payload), Sealing.ENTRY).decodeToString())
    }

    private fun QueueEntry.content(): MessageContent =
        contentKey.open<MessageContent>(content!!, Sealing.CONTENT, aad = (open() as QueueItem.NewMessage).message.id)!!

    private fun picture() = folder.newFile().let { MessageFile(it, key = "picture".byteInputStream().encryptTo(it), "image/png", "a.png") }

    /** Everything pushed from now on. */
    private fun TestScope.pushesOf(backend: FakeBackendApi) = mutableListOf<Push>().also { pushes ->
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { backend.pushes.collect { pushes += Push.parse(it)!! } }
    }

    /** [advanceUntilIdle] does not wait for the collector of [pushesOf]. */
    private fun TestScope.settle() {
        advanceUntilIdle()
        runCurrent()
    }

    private suspend fun expectError(httpStatus: Int, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: BackendException) {
            assertEquals(httpStatus, e.httpStatus)
            return
        }
        fail("expected HTTP $httpStatus")
    }

    @Test
    fun `a new device always finds the lines, once`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        val page = backend.read()
        val lines = page.entries.single()
        assertEquals(last, lines.previous)
        assertEquals("+12025550100", (lines.open() as QueueItem.Lines).lines.first().number)
        assertFalse(page.more || page.renew)

        assertEquals(listOf(lines), backend.read().entries)
        assertEquals(emptyList<QueueEntry>(), backend.read(lines.number).entries)
        backend.confirmQueue(ConfirmRequest(lines.number, key.publicKey, contentKey.publicKey))
        // For whoever starts at 0 again.
        val again = backend.read().entries.single()
        assertEquals(lines.number, again.previous)
        assertTrue(again.open() is QueueItem.Lines)
    }

    @Test
    fun `a device the backend has forgotten finds the lines, also when it asks with its old number`() = runTest {
        val backend = backend(backgroundScope)
        backend.login(LoginRequest("id-token", "d1", key.publicKey, contentKey.publicKey))
        val first = backend.read(after = now - 1).entries.single()
        assertEquals(0L, first.previous)
        assertTrue(first.open() is QueueItem.Lines)
    }

    @Test
    fun `a text, its delivery and the reply form one chain, by receipt and by push`() = runTest {
        val backend = backend(this)
        backend.signIn()
        val pushes = pushesOf(backend)
        val receipt = backend.send("m1", 1).entry!!
        assertEquals(last, receipt.previous)
        assertEquals("m1", (receipt.open() as QueueItem.NewMessage).message.id)
        settle()

        val pushed = pushes.map { it.entry }
        assertEquals(receipt.number, pushed.first().previous)
        assertEquals(QueueItem.NewStatus("m1", 1, MessageStatus.DELIVERED), pushed.first().open())
        assertEquals(pushed.first().number, pushed.last().previous)
        val reply = (pushed.last().open() as QueueItem.NewMessage).message
        assertEquals(MessageDirection.INBOUND, reply.direction)
        assertEquals("You said: \"hi\"" to null, pushed.last().content().text to reply.text)
        assertEquals(2, pushed.size)
        // The queue has the very same sealed entries.
        assertEquals(listOf(receipt) + pushed, backend.read().entries.dropLast(1))
    }

    @Test
    fun `only a higher attempt sends again, and a repeat gets the same entry`() = runTest {
        val backend = backend(this)
        backend.signIn()
        val first = backend.send("m1", 1, FakeBackendApi.NUMBER_UNDELIVERABLE)
        assertEquals(first, backend.send("m1", 1, FakeBackendApi.NUMBER_UNDELIVERABLE))
        advanceUntilIdle()
        val second = backend.send("m1", 2)
        assertEquals(2, (second.entry!!.open() as QueueItem.NewMessage).message.attempt)
        assertEquals(second, backend.send("m1", 1))
        assertEquals(second, backend.send("m1", 2))
        advanceUntilIdle()
        val statuses = backend.read().entries.map { it.open() }.filterIsInstance<QueueItem.NewStatus>()
        assertEquals(
            listOf(QueueItem.NewStatus("m1", 1, MessageStatus.FAILED), QueueItem.NewStatus("m1", 2, MessageStatus.DELIVERED)), statuses,
        )

        backend.confirmQueue(ConfirmRequest(Long.MAX_VALUE, key.publicKey, contentKey.publicKey))
        assertNull(backend.send("m1", 2).entry)
    }

    @Test
    fun `files are encrypted with the key in the content and end with the entry`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        val entry = backend.send("m1", 1, files = arrayOf(picture())).entry!!
        val number = entry.number
        val file = folder.newFile()
        file.outputStream().use { backend.downloadFile(number, 0, it) }
        val (name, fileKey) = entry.content().files.single().let { it.fileName to it.key!! }
        assertEquals("a.png" to "picture", name to file.decrypt(fileKey).use { it.readBytes() }.decodeToString())
        expectError(404) { backend.downloadFile(number, 1, file.outputStream()) }
        backend.confirmQueue(ConfirmRequest(number, key.publicKey, contentKey.publicKey))
        expectError(404) { backend.downloadFile(number, 0, file.outputStream()) }
    }

    @Test
    fun `read marks come back as a receipt`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        val pushes = pushesOf(backend)
        assertEquals(QueueItem.Read(listOf("m1", "m2")), backend.markRead(ReadRequest(listOf("m1", "m2"))).entry!!.open())
        assertEquals(emptyList<Push>(), pushes)
    }

    @Test
    fun `a call starts and ends as an entry, the first with the number`() = runTest {
        val backend = backend(this)
        backend.signIn()
        val pushes = pushesOf(backend)
        val callId = backend.simulateIncomingCall("+12025550123")
        settle()

        val (started, ended) = pushes.map { it.entry }.also { assertEquals(2, it.size) }
        assertEquals(last, started.previous)
        val start = started.open() as QueueItem.CallStarted
        assertEquals(QueueItem.CallStarted(callId, "line-1", CallDirection.INBOUND, "+12025550123", start.startedAt), start)
        assertEquals(started.number, ended.previous)
        val end = ended.open() as QueueItem.CallEnded
        assertEquals(QueueItem.CallEnded(callId, CallEndReason.TIMEOUT, answeredAt = null, end.endedAt), end)
    }

    @Test
    fun `of a call that finds the line busy only the end is pushed`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        backend.simulateIncomingCall()
        val pushes = pushesOf(backend)
        val callId = backend.simulateIncomingCall("+12025550142")
        runCurrent()

        val (start, end) = backend.read().entries.map { it.open() }.takeLast(3)
        assertEquals("+12025550142", (start as QueueItem.CallStarted).remoteNumber)
        assertEquals(callId to CallEndReason.BUSY, (end as QueueItem.CallEnded).let { it.callId to it.endReason })
        assertEquals(end, pushes.single().entry.open())
    }

    @Test
    fun `an own call is pushed as well, and a number without a plus is refused`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        val pushes = pushesOf(backend)
        // There is no media in this test.
        expectError(502) { backend.placeCall("c1", PlaceCallRequest("line-1", "+12025550123", "offer")) }
        backend.hangupCall("c1", HangupRequest())
        runCurrent()
        val (start, end) = pushes.map { it.entry.open() }
        assertEquals(CallDirection.OUTBOUND to "+12025550123", (start as QueueItem.CallStarted).let { it.direction to it.remoteNumber })
        assertEquals(CallEndReason.LOCAL_HANGUP, (end as QueueItem.CallEnded).endReason)
        expectError(400) { backend.placeCall("c2", PlaceCallRequest("line-1", "411", "offer")) }
        assertEquals(2, pushes.size)
    }

    @Test
    fun `signing out ends the token and the queue`() = runTest {
        val backend = backend(backgroundScope)
        backend.signIn()
        val waiting = backend.markRead(ReadRequest(listOf("m1"))).entry!!
        backend.logout()
        expectError(401) { backend.read() }
        now += 1_000
        backend.login(LoginRequest("id-token", "d1", key.publicKey, contentKey.publicKey))
        val first = backend.read().entries.single()
        assertEquals(0L, first.previous)
        assertTrue(first.number > waiting.number)
    }

    @Test
    fun `numbers go on after a restart, so that lost entries leave a gap`() = runTest {
        val before = backend(backgroundScope)
        before.signIn()
        val lost = before.markRead(ReadRequest(listOf("m1"))).entry!!
        val after = backend(backgroundScope)
        now -= 1_000
        val next = after.markRead(ReadRequest(listOf("m2"))).entry!!
        assertEquals(lost.number, next.previous)
        assertEquals(lost.number + 1, next.number)
    }

    @Test
    fun `token and key are renewed by age`() = runTest {
        val backend = backend(backgroundScope)
        val token = backend.signIn()
        now += TimeUnit.HOURS.toMillis(25)
        assertTrue(backend.read().renew)
        expectError(400) { backend.renewToken(RenewRequest(token.replaceFirst(".1.", ".3."))) }
        expectError(400) { backend.renewToken(RenewRequest("next")) }
        repeat(2) { backend.renewToken(RenewRequest(token.replaceFirst(".1.", ".2."))) }
        assertFalse(backend.read().renew)

        assertFalse(backend.confirmQueue(ConfirmRequest(0, key.publicKey, contentKey.publicKey)).rotate)
        now += TimeUnit.DAYS.toMillis(7)
        assertTrue(backend.confirmQueue(ConfirmRequest(0, key.publicKey, contentKey.publicKey)).rotate)
        assertFalse(backend.confirmQueue(ConfirmRequest(0, SealingKey.generate().publicKey, null)).rotate)
    }

    @Test
    fun `a push carries 1852 bytes and leaves out the entry above that`() {
        fun push(size: Int): Map<String, String> {
            val payload = Base64.getEncoder().encodeToString(Sealing.seal(key.publicKey, ByteArray(size), Sealing.ENTRY))
            val entry = QueueEntry(1_798_700_000_001, 1_798_700_000_000, key.id, payload)
            return FakeQueues.entryPush("0b8f6c1e-6a5d-4a52-9d0e-6f1f4f3b2a10", entry)
        }
        val whole = push(1_852)
        assertEquals(4_094, whole.entries.sumOf { it.key.length + it.value.length })
        assertEquals(setOf("deviceId", "number", "previous", "keyId", "entry"), whole.keys)
        assertEquals(setOf("deviceId", "number", "previous"), push(1_853).keys)
    }
}
