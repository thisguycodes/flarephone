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
 * Android's own "clear storage" would do the same, but Google Play services may then clear the app's
 * Block Store as well, and with it the key of the backup.
 */

/** Closes the app and deletes everything it has stored. Does not return. */
suspend fun eraseAppData(context: Context) {
    withContext(Dispatchers.IO) { eraseMarker(context).createNewFile() }
    WorkManager.getInstance(context).cancelAllWork().await()
    context.getSystemService(NotificationManager::class.java).cancelAll()
    context.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
    withContext(Dispatchers.IO) { deleteAppData(context) }
    Process.killProcess(Process.myPid())
}

/**
 * To be called before anything opens a file. Deletes once more: until the process of [eraseAppData] was
 * gone, something in it could still write, and it may have been stopped halfway.
 */
fun finishErasing(context: Context) {
    val marker = eraseMarker(context)
    if (!marker.exists()) return
    deleteAppData(context)
    marker.delete()
}

private fun eraseMarker(context: Context) = File(context.dataDir, "erase")

/** Leaves the top folders, which Android has made, and what it links to from there. */
private fun deleteAppData(context: Context) {
    for (file in context.dataDir.listFiles().orEmpty()) {
        when {
            file == eraseMarker(context) || Files.isSymbolicLink(file.toPath()) -> continue
            file.isDirectory -> file.listFiles().orEmpty().forEach { it.deleteRecursively() }
            else -> file.delete()
        }
    }
}
