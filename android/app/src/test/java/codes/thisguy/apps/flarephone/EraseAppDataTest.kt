package codes.thisguy.apps.flarephone

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.work.WorkInfo
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.push.runningWorkManager
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
class EraseAppDataTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val marker = File(app.dataDir, "erase")

    private val files get() = app.dataDir.walk().filter { it.isFile && it != marker }.toList()

    @Before
    fun fill() {
        File(app.filesDir, "messages/deep").mkdirs()
        listOf(
            File(app.filesDir, "messages/deep/m1.0"), File(app.noBackupFilesDir, "identity.json"), File(app.cacheDir, "c"),
            app.getDatabasePath("messages.db").apply { parentFile!!.mkdirs() }, File(app.dataDir, "top"),
        ).forEach { it.writeText("x") }
        app.getSharedPreferences("p", Context.MODE_PRIVATE).edit().putString("a", "b").commit()
    }

    @Test
    fun `everything is stopped and deleted, then the process ends`() = runBlocking {
        val workManager = runningWorkManager(app)
        SyncWorker.enqueue(app)
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.notify(1, NotificationCompat.Builder(app, "c").setSmallIcon(1).build())

        val key = TestEncryption.key(KeystoreKey.MAIN)
        eraseAppData(app, TestEncryption)
        assertTrue(ShadowProcess.wasKilled(Process.myPid()))
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfosForUniqueWork("sync").get().single().state)
        assertEquals(emptyList<File>(), files.filter { "work" !in it.name })
        assertTrue(marker.exists())
        // What lingers on the flash cannot be read any more.
        assertNotEquals(key, TestEncryption.key(KeystoreKey.MAIN))
    }

    @Test
    fun `what is left is deleted at the next start, once`() {
        finishErasing(app, TestEncryption)
        assertTrue(files.isNotEmpty())

        // Stopped halfway, or written by a thread that was still running.
        marker.createNewFile()
        finishErasing(app, TestEncryption)
        assertEquals(emptyList<File>(), files)
        assertFalse(marker.exists())
        assertTrue(app.filesDir.isDirectory)
    }

    @Test
    fun `what the mock left is deleted, and nothing else`() {
        eraseMockData(app)
        finishErasing(app, TestEncryption)
        assertTrue(files.isNotEmpty())

        File(app.filesDir, "mock-server.json").writeText("{}")
        eraseMockData(app)
        finishErasing(app, TestEncryption)
        assertEquals(emptyList<File>(), files)
        assertFalse(marker.exists())
    }
}
