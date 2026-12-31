package codes.thisguy.apps.flarephone.backend

/**
 * Where the keys of the backups live: Android's Block Store, and nowhere else. It outlives the data of
 * the app and brings the key to the user's next phone. Every function throws [java.io.IOException] if
 * the store does not work, which does not mean that there is no key.
 */
interface BackupKeys {
    /** Whether the copy that leaves the phone is encrypted for the user alone. That takes a screen lock. */
    suspend fun endToEnd(): Boolean

    /** The key of the user [owner] (their id at Google), or null if there is none. */
    suspend fun read(owner: String): ByteArray?

    /** [cloud] also copies it to Google's backup; without it, an earlier copy there is deleted. */
    suspend fun save(owner: String, key: ByteArray, cloud: Boolean)
}
