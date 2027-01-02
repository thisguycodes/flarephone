package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.util.Log
import androidx.room.withTransaction
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.data.Attachment.Place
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
    private val db: AppDatabase,
    private val backend: BackendApi,
    private val identity: Identity,
    private val sync: Sync,
    private val queue: QueueStore,
    /** Runs [Sync]. */
    private val requestSync: () -> Unit,
) {
    /** [messages]: how many, roughly, to show how far it is. */
    @Serializable
    private class Header(val ownerId: String, val messages: Int)

    /** Its files follow, each after its length, or -1 for one that is missing. */
    @Serializable
    private class Entry(val message: Message, val read: Boolean)

    /** [files] as they have come, before they get their place. */
    private class Incoming(val entry: Entry, val files: List<File?>)

    private val messages = db.messageDao()
    private val calls = db.callDao()
    private val folder = File(context.cacheDir, FOLDER)

    fun isOwn(code: PairingCode) = code.isFor(identity.publicKey)

    // ---- The phone that has the messages ---------------------------------------------------------

    /**
     * The file for the phone with [code]; null if that is none of the user's. Throws [IOException] or
     * [codes.thisguy.apps.flarephone.backend.BackendException].
     */
    suspend fun write(code: PairingCode, progress: (Float) -> Unit): File? = withContext(Dispatchers.IO) {
        // What waits for this phone alone must come along.
        if (!sync.run()) throw IOException("The sync is not complete")
        val publicKey = backend.publicKeys().firstOrNull(code::isFor) ?: return@withContext null
        val file = File(newFolder(), FILE_NAME)
        try {
            file.outputStream().buffered().use { write(it, publicKey, code, progress) }
            file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    suspend fun write(out: OutputStream, publicKey: String, code: PairingCode, progress: (Float) -> Unit) {
        val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        out.write(Sealing.seal(publicKey, key, code.purpose))
        val encrypted = EncryptingStream(out, key)
        val data = DataOutputStream(encrypted)
        val total = messages.count()
        data.writeJson(Header(checkNotNull(db.stateDao().get()).ownerId, total))
        var done = 0
        var last = ""
        while (true) {
            val page = messages.page(after = last, PAGE).ifEmpty { break }
            // One that is still to be sent reaches the other phone when it is.
            page.filter { it.status != MessageStatus.QUEUED }.forEach { data.writeMessage(it) }
            last = page.last().id
            done += page.size
            progress(done / total.toFloat())
        }
        data.writeInt(0)
        data.writeJson(calls.all().flatMap { it.toItems() })
        encrypted.finish()
    }

    private fun DataOutputStream.writeMessage(record: MessageRecord) {
        writeJson(Entry(record.toMessage(), read = record.read != ReadState.UNREAD))
        record.attachments.forEachIndexed { position, attachment ->
            val file = context.messageFile(record.id, position)
            if (attachment.place != Place.HERE || !file.isFile) {
                writeLong(-1)
            } else {
                writeLong(file.length())
                file.inputStream().use { it.copyTo(this) }
            }
        }
    }

    // ---- The new phone -----------------------------------------------------------------------------

    /**
     * Null without a connection: the backend has to know the key that the code is for. From now on a file is expected, until
     * one was read to its end or [stopExpecting].
     */
    suspend fun newCode(): PairingCode? = withContext(Dispatchers.IO) {
        db.stateDao().expectHistory()
        if (sync.run()) PairingCode(identity.publicKey) else null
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
        val key = try {
            identity.key(code.keyId)?.open(sealed, code.purpose)
        } catch (_: GeneralSecurityException) {
            null
        } ?: return Received.WRONG_FILE
        val data = DataInputStream(DecryptingStream(input, key))
        val header = data.readJson<Header>()
        if (header?.ownerId != db.stateDao().get()?.ownerId) return Received.WRONG_FILE

        val incoming = newFolder()
        try {
            var done = 0
            generateSequence { data.readMessage(incoming) }.chunked(PAGE).forEach { page ->
                db.withTransaction { page.forEach { merge(it) } }
                done += page.size
                progress(done / header!!.messages.toFloat())
            }
            val items = data.readJson<List<QueueItem>>().orEmpty()
            db.withTransaction {
                for (item in items) {
                    if (item is QueueItem.CallStarted) calls.insertStart(item.toStart(telecomId = null))
                    if (item is QueueItem.CallEnded) calls.insertEnd(item.toEnd())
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
        val files = List(entry.message.media.size) {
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

    private suspend fun merge(incoming: Incoming) {
        val message = incoming.entry.message
        val read = if (incoming.entry.read) ReadState.READ else ReadState.UNREAD
        val known = messages.byIds(listOf(message.id)).firstOrNull()
        val attachments = message.media.mapIndexed { position, media ->
            // Here already, or about to be fetched.
            known?.attachments?.getOrNull(position)?.takeIf { it.place != Place.GONE }?.let { return@mapIndexed it }
            val arrived = incoming.files[position]?.renameTo(context.messageFile(message.id, position)) == true
            Attachment(media.contentType, media.fileName, if (arrived) Place.HERE else Place.GONE)
        }
        messages.upsert(
            known?.advancedTo(message.attempt, message.status, message.sentAt)
                ?.copy(attachments = attachments, read = if (known.read == ReadState.UNREAD) read else known.read)
                ?: message.toRecord(attachments, read),
        )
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
        private const val KEY_BYTES = 32
        private const val PAGE = 100
    }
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
        id, conversation.lineId, direction, from.orEmpty(), conversation.participants, text,
        attachments.map { MediaRef(it.contentType, it.fileName) }, status, sentAt, attempt,
    )
}

private fun CallRecord.toItems() = listOfNotNull(
    QueueItem.CallStarted(callId, lineId, direction, remoteNumber, startedAt),
    endedAt?.let { QueueItem.CallEnded(callId, checkNotNull(endReason), answeredAt, it) },
)
