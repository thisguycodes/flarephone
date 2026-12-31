package codes.thisguy.apps.flarephone.push

import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.data.FakeBackend
import codes.thisguy.apps.flarephone.data.TestPhone
import codes.thisguy.apps.flarephone.data.inbound
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `unreadable calls wait in one job`() {
        repeat(2) { UnreadableCallWorker.enqueue(context) }
        assertEquals(NetworkType.CONNECTED, workManager.getWorkInfosForUniqueWork("unreadable-call").get().single().constraints.requiredNetworkType)
    }

    @Test
    fun `the backup waits for the charger, the restore does not, and each is one job`() {
        repeat(2) {
            BackupWorker.enqueue(context)
            RestoreWorker.enqueue(context)
        }
        fun constraints(name: String) = workManager.getWorkInfosForUniqueWork(name).get().single().constraints
        assertTrue(constraints("backup").requiresCharging())
        assertFalse(constraints("restore").requiresCharging())
        assertEquals(List(2) { NetworkType.CONNECTED }, listOf("backup", "restore").map { constraints(it).requiredNetworkType })

        val waiting = workManager.getWorkInfosForUniqueWork("restore").get().single().id
        RestoreWorker.enqueue(context, ExistingWorkPolicy.REPLACE)
        assertTrue(workManager.getWorkInfosForUniqueWork("restore").get().single { !it.state.isFinished }.id != waiting)
    }

    @Test
    fun `a completed read and a push in order put the next run by itself an hour away, a failed read leaves it`() = runBlocking {
        val phone = TestPhone(upToDate = { SyncWorker.scheduleNext(context) })
        fun hourly() = workManager.getWorkInfosForUniqueWork("hourly-sync").get().single()

        assertTrue(phone.sync.run())
        val first = hourly()
        val hour = Duration.ofHours(1).toMillis()
        assertEquals(System.currentTimeMillis() + hour.toDouble(), first.nextScheduleTimeMillis.toDouble(), 10_000.0)
        assertEquals(hour, first.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)

        Thread.sleep(2) // The next time must differ.
        phone.backend.onRead = { throw FakeBackend.networkError() }
        assertFalse(phone.sync.run())
        assertEquals(first.nextScheduleTimeMillis, hourly().nextScheduleTimeMillis)

        phone.push(phone.backend.put(QueueItem.NewMessage(inbound("m1"))))
        val second = hourly()
        assertTrue(second.nextScheduleTimeMillis > first.nextScheduleTimeMillis)

        Thread.sleep(2)
        phone.backend.onRead = {}
        assertTrue(phone.sync.run())
        assertTrue(hourly().nextScheduleTimeMillis > second.nextScheduleTimeMillis)
        assertEquals(first.id, hourly().id)
        phone.db.close()
    }
}
