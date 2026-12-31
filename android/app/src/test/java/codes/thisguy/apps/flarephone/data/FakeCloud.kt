package codes.thisguy.apps.flarephone.data

import android.app.PendingIntent
import codes.thisguy.apps.flarephone.backend.BackupKeys
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import java.io.IOException

/** The Block Store of one user. */
class FakeKeys(var key: ByteArray? = null) : BackupKeys {
    var locked = true
    var broken = false
    var inCloud = false

    override suspend fun endToEnd(): Boolean = locked
    override suspend fun read(owner: String): ByteArray? = if (broken) throw IOException("no Block Store") else key
    override suspend fun save(owner: String, key: ByteArray, cloud: Boolean) {
        if (broken) throw IOException("no Block Store")
        this.key = key
        inCloud = cloud
    }
}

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

    override suspend fun write(id: String?, name: String, mac: String, content: ByteArray) {
        access("write $name")
        written += name
        if (id == null) add(name, content, mac) else put(id, name, content, mac)
    }

    private suspend fun access(what: String) {
        if (refused) throw DriveNotAllowedException()
        onAccess(what)
    }
}
