package codes.thisguy.apps.flarephone.data

import android.app.KeyguardManager
import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.security.KeyStoreException
import android.security.keystore.UserNotAuthenticatedException
import android.util.Log
import codes.thisguy.apps.flarephone.Encryption
import codes.thisguy.apps.flarephone.KeystoreKey
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.encrypted
import java.io.IOException
import java.security.InvalidKeyException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Null while the phone is locked: then Android refuses the key. Any other failure of the key is thrown. */
fun openMessages(context: Context, encryption: Encryption): AppDatabase? {
    if (context.isLocked) return null
    return try {
        encrypted(context, AppDatabase::class.java, AppDatabase.NAME, KeystoreKey.MAIN, encryption).build()
    } catch (e: InvalidKeyException) {
        // The phone has been locked since, or the Keystore does not know yet that it is unlocked.
        val locked = e is UserNotAuthenticatedException || (e.cause as? KeyStoreException)?.requiresUserAuthentication() == true
        if (locked) null else throw e
    }
}

/** In a work profile with its own lock: whether the profile is. */
private val Context.isLocked get() = getSystemService(KeyguardManager::class.java).isDeviceLocked

/** The one way to the messages and the history of calls. */
class Vault(
    private val context: Context,
    private val encryption: Encryption,
    private val identity: Identity,
    private val plain: PlainData,
    private val scope: CoroutineScope,
    /** What has waited for [plain] can be merged now. */
    private val onTakenOver: suspend () -> Unit,
) {
    private val lock = Mutex()
    private var messages: AppDatabase? = null
    private var takeover: Job? = null

    private val _keyRefused = MutableStateFlow(false)

    /**
     * Android refuses the key although nothing is locked. So it is in a new work profile: the Keystore hears of its state only when
     * the phone is next locked and unlocked, or started (TrustManagerService.setDeviceLockedForUser, Android 17).
     */
    val keyRefused: StateFlow<Boolean> = _keyRefused.asStateFlow()

    /** Once everything is in it. It stays open: nobody is told when the phone gets locked, and a query may be running. */
    private val opened = MutableStateFlow<AppDatabase?>(null)

    /** Null while the phone is locked, also if the database is open. Null as well while [plain] is being taken over. */
    suspend fun open(): AppDatabase? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (context.isLocked) return@withLock null
            opened.value?.let { return@withLock it }
            val db = messages ?: openMessages(context, encryption)?.also { messages = it }
            _keyRefused.value = db == null && !context.isLocked
            if (db == null) return@withLock null
            // First the private half is stored, then the public one is told.
            if (identity.contentKey == null) identity.contentKey = db.contentKeyDao().next(current = null)
            if (plain.exists) {
                // Not in here: the push of a call may be waiting behind the one that asks.
                if (takeover?.isActive != true) takeover = scope.launch { takeOver(db) }
                return@withLock null
            }
            opened.value = db
            db
        }
    }

    private suspend fun takeOver(db: AppDatabase) {
        try {
            plain.moveTo(db)
        } catch (e: IOException) {
            return postponed(e)
        } catch (e: SQLiteFullException) {
            return postponed(e)
        }
        opened.value = db
        onTakenOver()
    }

    /** No space. The next [open] goes on with it. */
    private fun postponed(e: Exception) {
        Log.w("Vault", "The old data is not taken over yet: ${e.javaClass.simpleName}")
    }

    /** For the screens: waits until the database is open for the first time. */
    suspend fun db(): AppDatabase = open() ?: opened.filterNotNull().first()

    /** See [db]. */
    fun <T> observe(query: (AppDatabase) -> Flow<T>): Flow<T> = flow { emitAll(query(db())) }
}
