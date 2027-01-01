package codes.thisguy.apps.flarephone.backend

import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** What this installation is to the backend: its id, its keys and its token. Never log any of it. */
class Identity(file: File) {
    @Serializable
    private data class Stored(
        val deviceId: String,
        val activeKeyId: String,
        /** Newest last. */
        val keys: List<SealingKey>,
        val token: String? = null,
        /** Made here and perhaps already known to the backend. */
        val nextToken: String? = null,
        val installationId: String? = null,
        /** The user's id at Google. */
        val ownerId: String? = null,
        val backupKey: String? = null,
    )

    private val file = AtomicFile(file)
    private var stored: Stored = if (file.exists()) {
        BackendJson.decodeFromString(this.file.readFully().decodeToString())
    } else {
        create(ownerId = null).also(::write)
    }

    private val _token = MutableStateFlow(stored.token)

    /** Null until the sign-in, and again once the backend has refused it. */
    val token: StateFlow<String?> = _token.asStateFlow()

    val deviceId: String
        @Synchronized get() = stored.deviceId

    /** Of the only key that the backend is ever told. */
    val publicKey: String
        @Synchronized get() = checkNotNull(key(stored.activeKeyId)).publicKey

    /** Where FCM delivers to; null without Firebase. */
    var installationId: String?
        @Synchronized get() = stored.installationId
        @Synchronized set(value) = save(stored.copy(installationId = value))

    /**
     * The key of the backup; null until a passkey, or another phone, has brought it. It goes into Drive, sealed for
     * the user's passkey, and to a phone that the user pairs.
     */
    var backupKey: ByteArray?
        @Synchronized get() = stored.backupKey?.let(Base64.getDecoder()::decode)
        @Synchronized set(value) = save(stored.copy(backupKey = value?.let(Base64.getEncoder()::encodeToString)))

    /** Newest last. They go into the backup, and nowhere else. */
    val keys: List<SealingKey>
        @Synchronized get() = stored.keys

    @Synchronized
    fun key(id: String): SealingKey? = stored.keys.firstOrNull { it.id == id }

    /** Adds the keys of earlier installations, for what still waits for them. */
    @Synchronized
    fun addOlderKeys(older: List<SealingKey>) {
        val own = stored.keys.map { it.id }.toSet()
        save(stored.copy(keys = older.distinctBy { it.id }.filter { it.id !in own } + stored.keys))
    }

    /** Makes a new pair and drops all but it and the active one. The backend learns of it after [activateNewestKey]. */
    @Synchronized
    fun rotateKeys() = save(stored.copy(keys = listOf(checkNotNull(key(stored.activeKeyId)), SealingKey.generate())))

    /** Once it is in the backup. */
    @Synchronized
    fun activateNewestKey() = save(stored.copy(activeKeyId = stored.keys.last().id))

    /**
     * To be called before the backend hears of this device, which it then ties to [ownerId]. For somebody
     * else than before this becomes a new device.
     */
    @Synchronized
    fun claim(ownerId: String) = save(
        if (stored.ownerId == null || stored.ownerId == ownerId) stored.copy(ownerId = ownerId) else create(ownerId),
    )

    @Synchronized
    fun signedIn(token: String) = save(stored.copy(token = token, nextToken = null))

    /** The token and its successor, which stays the same until it has taken over. Null without a token. */
    @Synchronized
    fun succession(): Pair<String, String>? {
        val token = stored.token ?: return null
        val next = stored.nextToken ?: run {
            val (person, number) = token.split('.')
            val random = ByteArray(32).also(SecureRandom()::nextBytes)
            "$person.${number.toLong() + 1}." + Base64.getUrlEncoder().withoutPadding().encodeToString(random)
        }
        save(stored.copy(nextToken = next))
        return token to next
    }

    /** [next] replaces [token], unless a sign-in has done so meanwhile. Null: the backend refuses [token]. */
    @Synchronized
    fun replace(token: String, next: String?) {
        if (stored.token == token) save(stored.copy(token = next, nextToken = null))
    }

    private fun create(ownerId: String?): Stored {
        val key = SealingKey.generate()
        return Stored(UUID.randomUUID().toString(), key.id, listOf(key), ownerId = ownerId)
    }

    private fun save(new: Stored) {
        write(new)
        stored = new
        _token.value = new.token
    }

    private fun write(new: Stored) {
        val stream = file.startWrite()
        stream.write(BackendJson.encodeToString(new).toByteArray())
        file.finishWrite(stream)
    }
}

/** The content of [sealed], or null if it was made for an unknown key, is damaged, or is not a [T] this version knows. */
inline fun <reified T> Identity.open(keyId: String, sealed: String, purpose: String): T? = try {
    key(keyId)?.open(Base64.getDecoder().decode(sealed), purpose)?.let { BackendJson.decodeFromString<T>(it.decodeToString()) }
} catch (e: GeneralSecurityException) {
    notReadable(purpose, e)
} catch (e: IllegalArgumentException) { // Not base64, or not the expected JSON.
    notReadable(purpose, e)
}

@PublishedApi
internal fun notReadable(purpose: String, e: Exception): Nothing? {
    // The message of the exception can quote the content.
    Log.w("Identity", "$purpose not readable: ${e.javaClass.simpleName}")
    return null
}
