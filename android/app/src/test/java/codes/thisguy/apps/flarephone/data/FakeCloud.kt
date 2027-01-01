package codes.thisguy.apps.flarephone.data

import android.app.PendingIntent
import android.content.Context
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.PasskeyException
import codes.thisguy.apps.flarephone.backend.PasskeySecret
import codes.thisguy.apps.flarephone.backend.Passkeys
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID

/** The password manager of one user, who agrees to everything. */
class FakePasskeyProvider : Passkeys {
    private val secrets = LinkedHashMap<String, ByteArray>()
    val ids get() = secrets.keys.toList()

    /** What the user was asked for: null is a new passkey. */
    val asked = mutableListOf<List<String>?>()

    /** As the password manager shows them. */
    val userNames = mutableListOf<String>()

    /** Runs before each answer and may throw. */
    var onAsk: suspend (ids: List<String>?) -> Unit = {}

    /** Of the ids asked for, the one the user takes. */
    var choice: (List<String>) -> String = { it.first() }

    override suspend fun create(activity: Context, userName: String): String {
        userNames += userName
        asked += null
        onAsk(null)
        return add()
    }

    override suspend fun secret(activity: Context, ids: List<String>): PasskeySecret {
        asked += ids
        onAsk(ids)
        return choice(ids).let { PasskeySecret(it, secrets[it] ?: throw PasskeyException("no such passkey")) }
    }

    fun forgetAll() = secrets.clear()

    /** A passkey for [key], as an earlier phone has left it. */
    fun protect(key: ByteArray, drive: FakeDrive) {
        val id = add()
        val name = PasskeyFile.name(BackupCipher(key).id, id)
        drive.add(name, BackupCipher(secrets.getValue(id)).seal(name, key), mac = "")
    }

    private fun add() = UUID.randomUUID().toString().also { secrets[it] = newKey() }
}

fun newKey() = ByteArray(BackupCipher.KEY_BYTES).also(SecureRandom()::nextBytes)

/** The Drive of one user. */
class FakeDrive : DriveFiles {
    class Stored(val file: DriveFile, val content: ByteArray)

    /** By id. */
    val stored = LinkedHashMap<String, Stored>()
    var question: PendingIntent? = null
    var refused = false
    val written = mutableListOf<String>()

    /** Runs before each access and may throw. */
    var onAccess: suspend (what: String) -> Unit = {}
    private var ids = 0

    val names get() = stored.values.map { it.file.name }
    val passkeyFiles get() = names.filter(PasskeyFile::isFile)

    /** All but [passkeyFiles]. */
    val backups get() = stored.filterValues { !PasskeyFile.isFile(it.file.name) }
    fun deleteBackups() = backups.keys.forEach(stored::remove)

    fun add(name: String, content: ByteArray, mac: String? = null): String {
        val id = "id${++ids}"
        put(id, name, content, mac)
        return id
    }

    private fun put(id: String, name: String, content: ByteArray, mac: String?) {
        stored[id] = Stored(DriveFile.of(id, name, "2026-12-31T10:00:%02d.000Z".format(++ids % 60), mac), content)
    }

    override suspend fun permission(email: String): PendingIntent? = question

    override suspend fun list(): List<DriveFile> {
        access("list")
        return stored.values.map { it.file }
    }

    override suspend fun read(id: String): ByteArray {
        access("read ${stored[id]?.file?.name}")
        return stored[id]?.content ?: throw IOException("404")
    }

    override suspend fun write(id: String?, name: String, mac: String, content: ByteArray): String {
        access("write $name")
        written += name
        if (id == null) return add(name, content, mac)
        put(id, name, content, mac)
        return id
    }

    override suspend fun delete(id: String) {
        access("delete ${stored[id]?.file?.name}")
        stored.remove(id) ?: throw IOException("404")
    }

    private suspend fun access(what: String) {
        if (refused) throw DriveNotAllowedException()
        onAccess(what)
    }
}
