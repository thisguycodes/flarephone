package codes.thisguy.apps.flarephone

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.Process
import androidx.work.WorkManager
import androidx.work.await
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * Android's own "clear storage" would also take the permissions away that the user has given.
 */

/** Closes the app and deletes everything it has stored. Does not return. */
suspend fun eraseAppData(context: Context, encryption: Encryption) {
    withContext(Dispatchers.IO) { eraseMarker(context).createNewFile() }
    WorkManager.getInstance(context).cancelAllWork().await()
    context.getSystemService(NotificationManager::class.java).cancelAll()
    context.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
    withContext(Dispatchers.IO) { deleteAppData(context, encryption) }
    Process.killProcess(Process.myPid())
}

/**
 * Up to version 0.1.27 the mock was published under the id that the real app has now. Has [finishErasing] delete
 * what it left, all of it invented. The file belongs to its backend and is there while somebody is signed in.
 */
fun eraseMockData(context: Context) {
    if (File(context.filesDir, "mock-server.json").exists()) eraseMarker(context).createNewFile()
}

/**
 * To be called before anything opens a file. Deletes once more: until the process of [eraseAppData] was
 * gone, something in it could still write, and it may have been stopped halfway.
 */
fun finishErasing(context: Context, encryption: Encryption) {
    val marker = eraseMarker(context)
    if (!marker.exists()) return
    deleteAppData(context, encryption)
    marker.delete()
}

private fun eraseMarker(context: Context) = File(context.dataDir, "erase")

/** Leaves the top folders, which Android has made, and what it links to from there. */
private fun deleteAppData(context: Context, encryption: Encryption) {
    // What may linger on the flash cannot be read without them.
    encryption.deleteKeys()
    for (file in context.dataDir.listFiles().orEmpty()) {
        when {
            file == eraseMarker(context) || Files.isSymbolicLink(file.toPath()) -> continue
            file.isDirectory -> file.listFiles().orEmpty().forEach { it.deleteRecursively() }
            else -> file.delete()
        }
    }
}
