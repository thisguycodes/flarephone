package codes.thisguy.apps.flarephone.backend

import android.app.PendingIntent
import android.content.Context
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * mock flavor: a folder of the app stands in for Google Drive, so nothing outlives a sign-out. The first
 * look into it finds the [SeedBackup] of an earlier phone, whose passkey [FakePasskeys] has.
 */
object BackupModule {
    val passkeys: Passkeys = FakePasskeys

    @Suppress("UNUSED_PARAMETER")
    fun drive(context: Context, owner: suspend () -> String): DriveFiles =
        FolderDrive(File(context.filesDir, "mock-drive"), SeedBackup::write)
}

/** The user agrees to everything at once, and all passkeys have the same secret. */
object FakePasskeys : Passkeys {
    val SECRET = ByteArray(32) { it.toByte() }

    override suspend fun create(activity: Context, userName: String): String = UUID.randomUUID().toString()

    override suspend fun secret(activity: Context, ids: List<String>) = PasskeySecret(ids.first(), SECRET)
}

/** The id of a file is its name. Each one has its mac beside it. */
class FolderDrive(private val folder: File, private val seed: suspend (DriveFiles) -> Unit) : DriveFiles {
    private val macs = File(folder, "macs")
    private val seeding = Mutex()

    override suspend fun permission(email: String): PendingIntent? = null

    override suspend fun list(): List<DriveFile> {
        // Nobody may see half of it.
        seeding.withLock { if (folder.mkdirs()) seed(this) }
        return synchronized(this) {
            folder.listFiles().orEmpty().filter { it.isFile }.map {
                DriveFile.of(it.name, it.name, Instant.ofEpochMilli(it.lastModified()).toString(), File(macs, it.name).readText())
            }
        }
    }

    override suspend fun read(id: String): ByteArray = synchronized(this) {
        File(folder, id).takeIf { it.isFile }?.readBytes() ?: throw IOException("no such file")
    }

    override suspend fun write(id: String?, name: String, mac: String, content: ByteArray): String = synchronized(this) {
        macs.mkdirs()
        File(macs, name).writeText(mac)
        File(folder, name).writeBytes(content)
        name
    }

    override suspend fun delete(id: String) {
        synchronized(this) {
            File(folder, id).delete()
            File(macs, id).delete()
        }
    }
}
