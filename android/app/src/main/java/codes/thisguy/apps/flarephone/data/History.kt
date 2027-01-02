package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.util.Log
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageContent
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

enum class Received {
    ALL,
    /** Nothing was changed. */
    WRONG_FILE,
    /** What could be read is here now. */
    INCOMPLETE,
}

/**
 * Takes the history to another phone of the user, in one file that only the phone with the [PairingCode] can read. It starts
 * with a random key, sealed for that phone. The rest is encrypted with that key ([EncryptingStream]): a [Header], each
 * message with its files, and the calls.
 */
class History(
    private val context: Context,
    private val phone: PhoneDatabase,
    private val vault: Vault,
    private val backend: BackendApi,
    private val identity: Identity,
    private val sync: Sync,
    private val queue: QueueStore,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
) {
    /** [files] as they have come, before they get their place. */
    private class Incoming(val entry: Entry, val files: List<File?>)

    private val folder = File(context.cacheDir, FOLDER)

    fun isOwn(code: PairingCode) = identity.contentKey?.let(code::isFor) == true

    // ---- The phone that has the messages ---------------------------------------------------------

    /**
     * The file for the phone with [code]; null if that is none of the user's. Throws [IOException] or
     * [codes.thisguy.apps.flarephone.backend.BackendException].
     */
    suspend fun write(code: PairingCode, progress: (Float) -> Unit): File? = withContext(Dispatchers.IO) {
        // What waits for this phone alone must come along.
        if (!sync.run()) throw IOException("The sync is not complete")
        val db = vault.db()
        queue.settle()
        val ownerId = checkNotNull(phone.stateDao().get()).ownerId
        val publicKey = backend.publicKeys().firstOrNull(code::isFor) ?: return@withContext null
        val file = File(newFolder(), FILE_NAME)
        try {
            file.outputStream().buffered().use { context.writeHistory(db, ownerId, it, publicKey, code, progress) }
            file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    // ---- The new phone -----------------------------------------------------------------------------

    /**
     * Null without a connection: the backend has to know the key that the code is for. From now on a file is expected, until
     * one was read to its end or [stopExpecting].
     */
    suspend fun newCode(): PairingCode? = withContext(Dispatchers.IO) {
        vault.db()
        phone.stateDao().expectHistory()
        if (sync.run()) PairingCode(checkNotNull(identity.contentKey)) else null
    }

    /** Once the code is gone, no file can be read any more. */
    suspend fun stopExpecting() {
        if (queue.stopExpectingHistory()) requestSync()
    }

    /**
     * Adds what is in [file]. Nothing that is here already gets older or lost, so it can be repeated, also after it was
     * interrupted.
     */
    suspend fun read(code: PairingCode, file: Uri, progress: (Float) -> Unit): Received = withContext(Dispatchers.IO) {
        try {
            val input = context.contentResolver.openInputStream(file) ?: throw FileNotFoundException()
            input.buffered().use { read(it, code, progress) }
        } catch (e: IOException) {
            incomplete(e)
        } catch (e: SerializationException) { // From a newer version.
            incomplete(e)
        } catch (e: SQLiteException) { // No space.
            incomplete(e)
        }
    }

    private fun incomplete(e: Exception): Received {
        // The message of the exception can quote the content.
        Log.w("History", "Not readable to the end: ${e.javaClass.simpleName}")
        return Received.INCOMPLETE
    }

    private suspend fun read(input: InputStream, code: PairingCode, progress: (Float) -> Unit): Received {
        val sealed = input.readNBytes(Sealing.ENCAPSULATED_BYTES + KEY_BYTES + Sealing.TAG_BYTES)
        val db = vault.db()
        val key = try {
            db.contentKeyDao().byId(code.keyId)?.key?.open(sealed, code.purpose)
        } catch (_: GeneralSecurityException) {
            null
        } ?: return Received.WRONG_FILE
        val data = DataInputStream(DecryptingStream(input, key))
        val header = data.readJson<Header>()
        if (header?.ownerId != phone.stateDao().get()?.ownerId) return Received.WRONG_FILE

        val incoming = newFolder()
        try {
            var done = 0
            generateSequence { data.readMessage(incoming) }.chunked(PAGE).forEach { page ->
                val arrived = db.withTransaction { page.flatMap { merge(db.messageDao(), it) } }
                // Only now: a file without its key would be useless. If it stops before, the next try brings the files.
                arrived.forEach { (file, place) -> file.renameTo(place) }
                done += page.size
                progress(done / header!!.messages.toFloat())
            }
            val items = data.readJson<List<QueueItem>>().orEmpty()
            db.withTransaction {
                for (item in items) {
                    if (item is QueueItem.CallStarted) db.callDao().insertStart(item.toStart(telecomId = null))
                    if (item is QueueItem.CallEnded) db.callDao().insertEnd(item.toEnd())
                }
            }
        } finally {
            incoming.deleteRecursively()
        }
        stopExpecting()
        return Received.ALL
    }

    /** Null at the end of the messages. */
    private fun DataInputStream.readMessage(folder: File): Incoming? {
        val entry = readJson<Entry>() ?: return null
        val files = List(entry.message.files) {
            val length = readLong()
            if (length == -1L) null else File.createTempFile("file", null, folder).also { copy(length, it) }
        }
        return Incoming(entry, files)
    }

    private fun DataInputStream.copy(length: Long, file: File) = file.outputStream().use { out ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var left = length
        while (left > 0) {
            val size = minOf(left, buffer.size.toLong()).toInt()
            readFully(buffer, 0, size)
            out.write(buffer, 0, size)
            left -= size
        }
        // Once the message is stored, nobody fetches the file again.
        out.fd.sync()
    }

    /** Returns the files that are to be moved, with their places. */
    private suspend fun merge(messages: MessageDao, incoming: Incoming): List<Pair<File, File>> {
        val (message, content, isRead) = incoming.entry.run { Triple(message, content, read) }
        val read = if (isRead) ReadState.READ else ReadState.UNREAD
        val known = messages.byIds(listOf(message.id)).firstOrNull()
        val missing = phone.fileDao().of(message.id).map { it.position }
        val arrived = mutableListOf<Pair<File, File>>()
        val attachments = content.files.mapIndexed { position, attachment ->
            val place = context.mediaFile(message.id, position)
            val file = incoming.files[position]
            // Here already, or about to be fetched.
            val keep = file == null || position in missing || known != null && place.isFile
            if (!keep) arrived += file to place
            known?.attachments?.getOrNull(position)?.takeIf { keep } ?: attachment
        }
        messages.upsert(
            known?.advancedTo(message.attempt, message.status, message.sentAt)
                ?.copy(attachments = attachments, read = if (known.read == ReadState.UNREAD) read else known.read)
                ?: message.toRecord(content, read),
        )
        return arrived
    }

    // ---- Files ---------------------------------------------------------------------------------------

    private fun newFolder(): File {
        deleteOldFiles()
        return File(folder, UUID.randomUUID().toString()).apply { mkdirs() }
    }

    /** Not those of today: Quick Share may still be reading one, and Android then starts this app for it. */
    fun deleteOldFiles() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        folder.listFiles().orEmpty().filter { it.lastModified() < old }.forEach { it.deleteRecursively() }
    }

    companion object {
        /** In the cache, and in res/xml/shared_files.xml. */
        private const val FOLDER = "history"

        /** What the user looks for on the other phone. */
        const val FILE_NAME = "Flarephone messages"
    }
}

private const val KEY_BYTES = 32
private const val PAGE = 100

/** [messages]: how many, roughly, to show how far it is. */
@Serializable
private class Header(val ownerId: String, val messages: Int)

/** Its files follow, encrypted as they are stored, each after its length, or -1 for one that is missing. */
@Serializable
private class Entry(val message: Message, val content: MessageContent, val read: Boolean)

/** Writes the history in [db], of the user [ownerId], for the phone that has [code] and [publicKey]. */
suspend fun Context.writeHistory(
    db: AppDatabase, ownerId: String, out: OutputStream, publicKey: String, code: PairingCode, progress: (Float) -> Unit,
) {
    val messages = db.messageDao()
    val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
    out.write(Sealing.seal(publicKey, key, code.purpose))
    val encrypted = EncryptingStream(out, key)
    val data = DataOutputStream(encrypted)
    val total = messages.count()
    data.writeJson(Header(ownerId, total))
    var done = 0
    var last = ""
    while (true) {
        val page = messages.page(after = last, PAGE).ifEmpty { break }
        // One that is still to be sent reaches the other phone when it is.
        page.filter { it.status != MessageStatus.QUEUED }.forEach { record ->
            data.writeJson(Entry(record.toMessage(), MessageContent(record.text, record.attachments), read = record.read != ReadState.UNREAD))
            record.attachments.indices.forEach { data.writeFile(mediaFile(record.id, it)) }
        }
        last = page.last().id
        done += page.size
        progress(done / total.toFloat())
    }
    data.writeInt(0)
    data.writeJson(db.callDao().all().flatMap { it.toItems() })
    encrypted.finish()
}

private fun DataOutputStream.writeFile(file: File) {
    if (!file.isFile) return writeLong(-1)
    writeLong(file.length())
    file.inputStream().use { it.copyTo(this) }
}

private inline fun <reified T> DataOutputStream.writeJson(value: T) {
    val json = BackendJson.encodeToString(value).toByteArray()
    writeInt(json.size)
    write(json)
}

/** Null if there is a 0 instead. */
private inline fun <reified T> DataInputStream.readJson(): T? {
    val size = readInt()
    if (size == 0) return null
    return BackendJson.decodeFromString<T>(ByteArray(size).also(::readFully).decodeToString())
}

private fun MessageRecord.toMessage(): Message {
    val conversation = Conversation.parse(conversationId)
    return Message(
        id, conversation.lineId, direction, from.orEmpty(), conversation.participants, files = attachments.size, status = status, sentAt = sentAt,
        attempt = attempt,
    )
}

private fun CallRecord.toItems() = listOfNotNull(
    QueueItem.CallStarted(callId, lineId, direction, remoteNumber, startedAt),
    endedAt?.let { QueueItem.CallEnded(callId, checkNotNull(endReason), answeredAt, it) },
)
