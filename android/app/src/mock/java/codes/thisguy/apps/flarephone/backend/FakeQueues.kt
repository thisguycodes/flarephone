package codes.thisguy.apps.flarephone.backend

import android.util.AtomicFile
import codes.thisguy.apps.flarephone.data.Attachment
import codes.thisguy.apps.flarephone.data.EncryptingStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * The part of the mock backend that knows devices: their tokens, keys and queues, sealed for real.
 * The entries live only in this process. [file] keeps the numbers of the signed-in device, so that a
 * new process goes on counting and the app can notice what was lost.
 */
class FakeQueues(
    file: File,
    private val lines: List<Line>,
    private val now: () -> Long,
    /** Gets the data of an FCM message. */
    private val push: (Map<String, String>) -> Unit,
) {
    @Serializable
    private class Device(
        val id: String, var publicKey: String, var contentKey: String? = null, var keySince: Long, var token: String, var tokenSince: Long, var last: Long = 0,
    ) {
        @Transient val entries = ArrayList<Waiting>()
    }

    /** [item] is only there to answer repeated requests. */
    private class Waiting(val entry: QueueEntry, val item: QueueItem, val files: List<ByteArray>)

    private val file = AtomicFile(file)

    /** The one with a token; null when signed out. */
    private var current: Device? =
        if (file.exists()) BackendJson.decodeFromString<Device>(this.file.readFully().decodeToString()) else null
    private val devices = listOfNotNull(current).associateByTo(LinkedHashMap()) { it.id }

    @Synchronized
    fun signIn(deviceId: String, publicKey: String, contentKey: String?): String {
        val token = newToken()
        val device = devices.getOrPut(deviceId) { Device(deviceId, publicKey, contentKey, now(), token, now()).also { add(it, QueueItem.Lines(lines)) } }
        device.token = token
        device.tokenSince = now()
        useKeys(device, publicKey, contentKey)
        current = device
        save()
        return token
    }

    @Synchronized
    fun signOut() {
        current?.let { devices -= it.id }
        current = null
        file.delete()
    }

    @Synchronized
    fun renew(nextToken: String) {
        val device = signedIn()
        if (nextToken == device.token) return
        if (numberOf(nextToken) != numberOf(device.token)!! + 1) throw BackendException(400, "invalid_request", "not the next token")
        device.token = nextToken
        device.tokenSince = now()
        save()
    }

    @Synchronized
    fun read(request: QueueRequest): QueuePage {
        val device = signedIn()
        useKeys(device, request.publicKey, request.contentKey)
        // The app learns its numbers only from the queue.
        if (request.after == 0L && device.entries.none { it.item is QueueItem.Lines }) add(device, QueueItem.Lines(lines))
        save()
        val waiting = device.entries.map { it.entry }.filter { it.number > request.after }
        return QueuePage(waiting.take(PAGE), more = waiting.size > PAGE, renew = now() - device.tokenSince > RENEW_AFTER_MS)
    }

    @Synchronized
    fun confirm(request: ConfirmRequest): ConfirmReply {
        val device = signedIn()
        useKeys(device, request.publicKey, request.contentKey)
        device.entries.removeAll { it.entry.number <= request.number }
        save()
        return ConfirmReply(rotate = now() - device.keySince > ROTATE_AFTER_MS)
    }

    @Synchronized
    fun file(number: Long, position: Int): ByteArray {
        val waiting = signedIn().entries.firstOrNull { it.entry.number == number }
        return waiting?.files?.getOrNull(position) ?: throw BackendException(404, "not_found", "no such file")
    }

    /**
     * Puts [item] into the queue of every device. The signed-in one is told by push, or by the
     * [Receipt] if this answers its own request. Not [pushed] is what another entry follows at once. The [text] and the [files]
     * of a message come apart from it.
     */
    @Synchronized
    fun put(item: QueueItem, text: String? = null, files: List<Pair<MessageFile, ByteArray>> = emptyList(), asReply: Boolean = false, pushed: Boolean = true): Receipt {
        var receipt = Receipt()
        for (device in devices.values) {
            val entry = add(device, item, text, files)
            if (device !== current) continue
            if (asReply) receipt = Receipt(entry) else if (pushed) push(entryPush(device.id, entry))
        }
        save()
        return receipt
    }

    /** The reply to a repeated request: the entry of message [id] in its latest attempt, if it still waits. */
    @Synchronized
    fun receiptFor(id: String): Receipt =
        Receipt(current?.entries?.lastOrNull { (it.item as? QueueItem.NewMessage)?.message?.id == id }?.entry)

    private fun signedIn() = current ?: throw BackendException(401, BackendException.UNAUTHORIZED, "signed out")

    private fun numberOf(token: String): Int? = TOKEN.matchEntire(token)?.groupValues?.get(1)?.toIntOrNull()

    private fun useKeys(device: Device, publicKey: String, contentKey: String?) {
        device.contentKey = contentKey ?: device.contentKey
        if (device.publicKey == publicKey) return
        device.publicKey = publicKey
        device.keySince = now()
    }

    private fun add(device: Device, item: QueueItem, text: String? = null, files: List<Pair<MessageFile, ByteArray>> = emptyList()): QueueEntry {
        val encrypted = files.map { (_, bytes) ->
            val key = ByteArray(32).also(SecureRandom()::nextBytes)
            key to ByteArrayOutputStream().also { out -> EncryptingStream(out, key).run { write(bytes); finish() } }.toByteArray()
        }
        val attachments = files.zip(encrypted) { (file), (key) -> Attachment(file.contentType, file.fileName, base64(key)) }
        val message = (item as? QueueItem.NewMessage)?.message
        val content = device.contentKey?.takeIf { message != null }
            ?.let { it to seal(it, BackendJson.encodeToString(MessageContent(text, attachments)), Sealing.CONTENT, aad = message!!.id) }
        val entry = QueueEntry(
            number = maxOf(now(), device.last + 1), previous = device.last,
            Sealing.keyId(device.publicKey), seal(device.publicKey, BackendJson.encodeToString(item), Sealing.ENTRY),
            content?.first?.let(Sealing::keyId), content?.second,
        )
        device.last = entry.number
        device.entries += Waiting(entry, item, encrypted.map { it.second })
        return entry
    }

    private fun seal(publicKey: String, json: String, purpose: String, aad: String = "") =
        base64(Sealing.seal(publicKey, json.toByteArray(), purpose, aad))

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun save() {
        val device = current ?: return
        val stream = file.startWrite()
        stream.write(BackendJson.encodeToString(device).toByteArray())
        file.finishWrite(stream)
    }

    companion object {
        /** What FCM accepts as data of one message, keys and values together. */
        private const val PUSH_BYTES = 4_096
        private const val PAGE = 200
        private val RENEW_AFTER_MS = TimeUnit.HOURS.toMillis(24)
        private val ROTATE_AFTER_MS = TimeUnit.DAYS.toMillis(7)
        private val TOKEN = Regex("""thisguy\.(\d+)\.[A-Za-z0-9_-]{43}""")

        private fun newToken(): String {
            val random = ByteArray(32).also(SecureRandom()::nextBytes)
            return "thisguy.1." + Base64.getUrlEncoder().withoutPadding().encodeToString(random)
        }

        /** The same sealed entry as in the queue if it fits, otherwise only its numbers. */
        fun entryPush(deviceId: String, entry: QueueEntry): Map<String, String> {
            val numbers = mapOf("deviceId" to deviceId, "number" to "${entry.number}", "previous" to "${entry.previous}")
            val content = if (entry.content == null) emptyMap() else mapOf("contentKeyId" to entry.contentKeyId!!, "content" to entry.content)
            val whole = numbers + mapOf("keyId" to entry.keyId, "entry" to entry.payload) + content
            return if (whole.entries.sumOf { it.key.length + it.value.length } <= PUSH_BYTES) whole else numbers
        }
    }
}
