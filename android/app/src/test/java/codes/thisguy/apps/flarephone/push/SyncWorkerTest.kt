package codes.thisguy.apps.flarephone.push

import androidx.room.Room
import androidx.work.NetworkType
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.FakeBackend
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.RecordingNotifications
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SyncWorkerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val workManager = installInertWorkManager(context)

    @Test
    fun `a new sync request replaces the waiting one`() {
        SyncWorker.enqueue(context)
        val first = workManager.getWorkInfosForUniqueWork("sync").get().single()
        SyncWorker.enqueue(context)

        val second = workManager.getWorkInfosForUniqueWork("sync").get().single { !it.state.isFinished }
        assertTrue(first.id != second.id)
        assertEquals(NetworkType.CONNECTED, second.constraints.requiredNetworkType)
    }

    @Test
    fun `a completed read puts the next run by itself an hour away, a failed one leaves it`() {
        val backend = FakeBackend()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val feed = ChangeSync(db, backend, FakeSession(), RecordingNotifications(), FakeContactNames()) { SyncWorker.scheduleNext(context) }
        fun hourly() = workManager.getWorkInfosForUniqueWork("hourly-sync").get().single()

        runBlocking { feed.sync() }
        val first = hourly()
        val hour = Duration.ofHours(1).toMillis()
        assertEquals(System.currentTimeMillis() + hour.toDouble(), first.nextScheduleTimeMillis.toDouble(), 10_000.0)
        assertEquals(hour, first.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)

        Thread.sleep(2) // The next time must differ.
        backend.onGetChanges = { throw FakeBackend.networkError() }
        assertThrows(BackendException::class.java) { runBlocking { feed.sync() } }
        assertEquals(first.nextScheduleTimeMillis, hourly().nextScheduleTimeMillis)

        backend.onGetChanges = {}
        runBlocking { feed.sync() }
        assertTrue(hourly().nextScheduleTimeMillis > first.nextScheduleTimeMillis)
        assertEquals(first.id, hourly().id)
        db.close()
    }
}
