package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import codes.thisguy.apps.flarephone.KeystoreFile
import codes.thisguy.apps.flarephone.KeystoreKey
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.setLocked
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.RuntimeEnvironment

const val REMOTE = "+12025550123"
const val THREAD = "line1:$REMOTE"
const val OTHER = "line1:$REMOTE,+12025550142"

/** With files of its own. */
fun phoneContext(name: String): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
    private val root = File(super.getDataDir(), name)
    private fun folder(name: String) = File(root, name).apply { mkdirs() }
    override fun getApplicationContext() = this
    override fun getDataDir() = root
    override fun getFilesDir() = folder("files")
    override fun getCacheDir() = folder("cache")
    override fun getNoBackupFilesDir() = folder("no_backup")
    override fun getDatabasePath(name: String) = File(folder("databases"), name)
    override fun deleteDatabase(name: String) = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
}

fun identity(context: Context) = Identity(
    KeystoreFile(File(context.noBackupFilesDir, "identity"), KeystoreKey.PUSH, TestEncryption), File(context.noBackupFilesDir, "identity.json"),
)

/** So that they do not share files. */
private var phones = 0

/** The parts that store and exchange data, signed in at a [FakeBackend]. A second one with the same [name] is the app after a restart. */
class TestPhone(upToDate: () -> Unit = {}, val name: String = "phone${phones++}", signIn: Boolean = true) {
    val context: Context = phoneContext(name)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val identity = identity(context)
    val phone = PhoneDatabase.open(context, TestEncryption)
    private val plain = PlainData(context, phone, identity).also { runBlocking { it.takeState() } }
    val vault: Vault = Vault(context, TestEncryption, identity, plain, scope) { queue.settle() }
    val backend = FakeBackend({ identity.publicKey }, { identity.contentKey })
    val notifications = RecordingNotifications()
    val names = FakeContactNames(mapOf(REMOTE to "ThisGuy"))
    val session = FakeSession()
    var syncRequests = 0
    var upToDates = 0
    val rung = mutableListOf<Pair<QueueItem.CallStarted, String?>>()
    private var now = System.currentTimeMillis()

    /** How much later it is than in reality, for what waits. */
    var later = 0L

    private val onUpToDate = {
        upToDates++
        upToDate()
    }
    val queue: QueueStore =
        QueueStore(context, phone, vault, identity, notifications, names, clock = { System.currentTimeMillis() + later })
    val sync = Sync(context, phone, vault, backend, identity, TokenRenewal(identity, backend), queue, onUpToDate)
    val history = History(context, phone, vault, backend, identity, sync, queue, requestSync = { syncRequests++ })
    val messages = MessageRepository(context, vault, phone, notifications, scope, requestSync = { syncRequests++ }, clock = { now++ })
    private val pushes = PushHandler(
        session, identity, phone, queue, names, ring = { call, name -> rung += call to name },
        onUpToDate, requestSync = { syncRequests++ },
    )

    init {
        if (signIn && identity.token.value == null) runBlocking {
            identity.signedIn("person.1.first")
            phone.stateDao().save(AppState("1", "thisguy@example.com", "ThisGuy", deviceId = identity.deviceId))
            vault.db()
        }
    }

    /** Also while the phone is locked, if it was open before. */
    val db: AppDatabase get() = runBlocking { vault.db() }

    fun lock() = setLocked(true)

    /** As when the user opens the app. */
    suspend fun unlock() {
        setLocked(false)
        queue.settle()
    }

    /** As when Android ends the process. */
    fun close() {
        // What cannot be cancelled ends first: it still uses the databases.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        phone.close()
        runBlocking { withTimeoutOrNull(100) { vault.db() } }?.close()
    }

    suspend fun state() = phone.stateDao().get()!!

    suspend fun push(entry: QueueEntry, deviceId: String = identity.deviceId) = push(
        mapOf(
            "deviceId" to deviceId, "number" to "${entry.number}", "previous" to "${entry.previous}",
            "keyId" to entry.keyId, "entry" to entry.payload,
        ) + if (entry.content == null) emptyMap() else mapOf("contentKeyId" to entry.contentKeyId!!, "content" to entry.content),
    )

    suspend fun push(data: Map<String, String>) = pushes.handle(data)

    suspend fun thread(id: String = THREAD) = messages.messages(id).first()

    suspend fun last() = state().last
}

fun inbound(id: String, text: String? = id, files: Int = 0, sentAt: Long = 10) = Message(
    id, "line1", MessageDirection.INBOUND, REMOTE, listOf(REMOTE), text, files, MessageStatus.RECEIVED, sentAt, attempt = 1,
)

fun outbound(id: String, status: MessageStatus, attempt: Int = 1, text: String? = id, files: Int = 0) = Message(
    id, "line1", MessageDirection.OUTBOUND, FakeBackend.OWN_NUMBER, listOf(REMOTE), text, files, status, sentAt = 20, attempt,
)

/** What the backend makes of a request. */
fun sent(id: String, request: SendMessageRequest, files: Int) = Message(
    id, request.lineId, MessageDirection.OUTBOUND, FakeBackend.OWN_NUMBER, request.to, request.text, files, MessageStatus.SENT,
    FakeBackend.SENT_AT, request.attempt,
)

fun started(id: String, direction: CallDirection = CallDirection.INBOUND) =
    QueueItem.CallStarted(id, "line1", direction, REMOTE, startedAt = 100)

/** Missed, if it was an inbound one. */
fun ended(id: String, reason: CallEndReason = CallEndReason.CALLER_CANCELLED, answeredAt: Long? = null) =
    QueueItem.CallEnded(id, reason, answeredAt, endedAt = 120)

/** What the user sees of a picture; null if it is not there. */
suspend fun TestPhone.picture(messageId: String, position: Int = 0): String? {
    if (phone.fileDao().of(messageId).any { it.position == position }) return null
    val key = db.messageDao().byIds(listOf(messageId)).single().attachments[position].key ?: return null
    return context.mediaFile(messageId, position).takeIf { it.isFile }?.decrypt(key)?.use { it.readBytes() }?.decodeToString()
}
