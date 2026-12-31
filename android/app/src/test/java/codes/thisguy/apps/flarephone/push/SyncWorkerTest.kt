package codes.thisguy.apps.flarephone.push

import androidx.work.NetworkType
import org.junit.Assert.assertEquals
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
}
