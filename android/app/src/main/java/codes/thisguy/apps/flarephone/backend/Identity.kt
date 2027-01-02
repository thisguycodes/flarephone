package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.KeystoreFile
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * What this installation is to the backend: its id, its keys and its token. Never log any of it. [plain] is where earlier
 * versions have kept it.
 */
class Identity(private val file: KeystoreFile, plain: File) {
    @Serializable
    private data class Stored(
        val deviceId: String,
        val activeKeyId: String,
        val keys: List<SealingKey>,
        val token: String? = null,
        /** Made here and perhaps already known to the backend. */
        val nextToken: String? = null,
        val installationId: String? = null,
        /** The user's id at Google. */
        val ownerId: String? = null,
        val contentKey: String? = null,
    )

    private var stored: Stored = when {
        plain.exists() -> BackendJson.decodeFromString<Stored>(plain.readText()).also(::write)
        file.exists -> BackendJson.decodeFromString(file.read().decodeToString())
        else -> create(ownerId = null).also(::write)
    }

    init {
        plain.delete()
    }

    private val _token = MutableStateFlow(stored.token)

    /** Null until the sign-in, and again once the backend has refused it. */
    val token: StateFlow<String?> = _token.asStateFlow()

    val deviceId: String
        @Synchronized get() = stored.deviceId

    /** Of the key for everything that has to be read on a locked phone, too. */
    val publicKey: String
        @Synchronized get() = checkNotNull(key(stored.activeKeyId)).publicKey

    /**
     * Of the key for the content of messages, which is a [codes.thisguy.apps.flarephone.data.ContentKey]. Null until the phone
     * is first unlocked with a version of the app that has one.
     */
    var contentKey: String?
        @Synchronized get() = stored.contentKey
        @Synchronized set(value) = save(stored.copy(contentKey = value))

    /** Where FCM delivers to; null without Firebase. */
    var installationId: String?
        @Synchronized get() = stored.installationId
        @Synchronized set(value) = save(stored.copy(installationId = value))

    @Synchronized
    fun key(id: String): SealingKey? = stored.keys.firstOrNull { it.id == id }

    /**
     * A new pair takes over, and [contentKey]. The one before stays, for what the backend seals until it knows the new one;
     * older ones go.
     */
    @Synchronized
    fun rotateKeys(contentKey: String) {
        val new = SealingKey.generate()
        save(stored.copy(activeKeyId = new.id, keys = listOf(checkNotNull(key(stored.activeKeyId)), new), contentKey = contentKey))
    }

    /**
     * To be called before the backend hears of this device, which it then ties to [ownerId]. For somebody
     * else than before this becomes a new device.
     */
    @Synchronized
    fun claim(ownerId: String) = save(
        if (stored.ownerId == null || stored.ownerId == ownerId) stored.copy(ownerId = ownerId) else create(ownerId, stored.contentKey),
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

    private fun create(ownerId: String?, contentKey: String? = null): Stored {
        val key = SealingKey.generate()
        return Stored(UUID.randomUUID().toString(), key.id, listOf(key), ownerId = ownerId, contentKey = contentKey)
    }

    private fun save(new: Stored) {
        write(new)
        stored = new
        _token.value = new.token
    }

    private fun write(new: Stored) = file.write(BackendJson.encodeToString(new).toByteArray())
}
