package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallAlert
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.push.PushHandler
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.robolectric.RuntimeEnvironment

const val REMOTE = "+12025550123"
const val THREAD = "line1:$REMOTE"
const val OTHER = "line1:$REMOTE,+12025550142"

/**
 * The parts that store and exchange data, signed in at a [FakeBackend]. Phones with a different [name] do
 * not share files. [drive] and [keys] belong to the user, so phones can share them.
 */
class TestPhone(
    upToDate: () -> Unit = {}, name: String = "phone", restored: Boolean = true,
    val drive: FakeDrive = FakeDrive(), val keys: FakeKeys = FakeKeys(),
) {
    val context: Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir() = File(super.getFilesDir(), name).apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(super.getNoBackupFilesDir(), name).apply { mkdirs() }
    }
    val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    val identity = Identity(File(context.noBackupFilesDir, "identity.json")).also { it.signedIn("person.1.first") }
    val backend = FakeBackend { identity.publicKey }
    val notifications = RecordingNotifications()
    val names = FakeContactNames(mapOf(REMOTE to "ThisGuy"))
    val session = FakeSession()
    var syncRequests = 0
    var upToDates = 0
    var unreadableCalls = 0
    val rung = mutableListOf<Pair<CallAlert, String?>>()
    private var now = 5_000_000L

    /** Of the backup. */
    var time = 1_000L

    /** Since the phone was started. */
    var uptime = 0L
    var restoreRequests = 0

    private val onUpToDate = {
        upToDates++
        upToDate()
    }
    val queue = QueueStore(db, identity, notifications, names)
    val sync = Sync(context, db, backend, identity, TokenRenewal(identity, backend), queue, onUpToDate)
    val messages = MessageRepository(
        context, db, notifications, CoroutineScope(SupervisorJob()), requestSync = { syncRequests++ }, clock = { now++ },
    )
    private val pushes = PushHandler(
        session, identity, db, queue, names, ring = { call, name -> rung += call to name },
        onUpToDate, requestSync = { syncRequests++ }, reportUnreadableCall = { unreadableCalls++ },
    )

    val backup = Backup(context, db, identity, backend, keys, drive, clock = { time })
    val restore = Restore(context, db, identity, backend, keys, drive, backup, notifications, requestSync = { syncRequests++ })
    val keyTransfer = KeyTransfer(db, identity, keys, drive, restore, requestRestore = { restoreRequests++ }, clock = { uptime })

    init {
        runBlocking { db.stateDao().save(AppState("1", "thisguy@example.com", "ThisGuy", restored = restored, lastBackup = 0)) }
    }

    suspend fun state() = db.stateDao().get()!!

    fun cipher() = BackupCipher(keys.key!!)

    suspend fun push(entry: QueueEntry, deviceId: String = identity.deviceId) = push(
        mapOf(
            "deviceId" to deviceId, "number" to "${entry.number}", "previous" to "${entry.previous}",
            "keyId" to entry.keyId, "entry" to entry.payload,
        ),
    )

    suspend fun push(data: Map<String, String>) = pushes.handle(data)

    suspend fun pushCall(call: CallAlert, publicKey: String = identity.publicKey) {
        val sealed = Sealing.seal(publicKey, BackendJson.encodeToString(call).toByteArray(), Sealing.CALL)
        push(
            mapOf(
                "deviceId" to identity.deviceId, "keyId" to Sealing.keyId(publicKey),
                "call" to Base64.getEncoder().encodeToString(sealed),
            ),
        )
    }

    suspend fun thread(id: String = THREAD) = messages.messages(id).first()

    suspend fun last() = db.stateDao().get()!!.last
}

fun inbound(id: String, text: String? = id, vararg media: MediaRef, sentAt: Long = 10) = Message(
    id, "line1", MessageDirection.INBOUND, REMOTE, listOf(REMOTE), text, media.toList(), MessageStatus.RECEIVED, sentAt, attempt = 1,
)

fun outbound(id: String, status: MessageStatus, attempt: Int = 1, text: String? = id, vararg media: MediaRef) = Message(
    id, "line1", MessageDirection.OUTBOUND, FakeBackend.OWN_NUMBER, listOf(REMOTE), text, media.toList(), status, sentAt = 20, attempt,
)

/** What the backend makes of a request. */
fun sent(id: String, request: SendMessageRequest, files: Int) = Message(
    id, request.lineId, MessageDirection.OUTBOUND, FakeBackend.OWN_NUMBER, request.to, request.text,
    List(files) { MediaRef("image/jpeg") }, MessageStatus.SENT, FakeBackend.SENT_AT, request.attempt,
)

fun missedCall(id: String) = CallInfo(
    id, CallDirection.INBOUND, "line1", from = REMOTE, to = FakeBackend.OWN_NUMBER,
    endReason = CallEndReason.CALLER_CANCELLED, startedAt = 100, endedAt = 120,
)
