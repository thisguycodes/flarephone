package codes.thisguy.apps.flarephone.backend

import android.app.PendingIntent
import android.content.Context
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * mock flavor: folders of the app stand in for Google Drive and Block Store, so nothing outlives a
 * sign-out. The first look into the Drive finds the [SeedBackup] of an earlier phone.
 */
object BackupModule {
    fun keys(context: Context): BackupKeys = FileKeys(File(context.filesDir, "mock-block-store"))

    @Suppress("UNUSED_PARAMETER")
    fun drive(context: Context, owner: suspend () -> String): DriveFiles =
        FolderDrive(File(context.filesDir, "mock-drive")) { SeedBackup.write(it, keys(context)) }
}

/** It behaves as if a screen lock were always set. */
class FileKeys(private val folder: File) : BackupKeys {
    override suspend fun endToEnd(): Boolean = true

    override suspend fun read(owner: String): ByteArray? = File(folder, owner).takeIf { it.isFile }?.readBytes()

    override suspend fun save(owner: String, key: ByteArray, cloud: Boolean) {
        folder.mkdirs()
        File(folder, owner).writeBytes(key)
    }
}

/** The id of a file is its name. Each one has its mac beside it. */
class FolderDrive(private val folder: File, private val seed: suspend (DriveFiles) -> Unit) : DriveFiles {
    private val macs = File(folder, "macs")

    override suspend fun permission(email: String): PendingIntent? = null

    override suspend fun list(): List<DriveFile> {
        if (folder.mkdirs()) seed(this)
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
