package codes.thisguy.apps.flarephone.push

import android.app.Application
import androidx.work.NetworkType
import androidx.work.WorkInfo
import codes.thisguy.apps.flarephone.messaging.WorkManagerSendScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UserWorkTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private val workManager = installInertWorkManager(context)

    private fun states(uniqueName: String): List<WorkInfo.State> =
        workManager.getWorkInfosForUniqueWork(uniqueName).get().map { it.state }

    @Test
    fun `messages of one conversation wait for each other`() {
        val scheduler = WorkManagerSendScheduler(context)
        scheduler.enqueue("m1", "a")
        scheduler.enqueue("m2", "a")
        scheduler.enqueue("m3", "b")

        assertEquals(1, states("send-a").count { it == WorkInfo.State.BLOCKED })
        assertEquals(2, states("send-a").size)
        assertTrue(WorkInfo.State.BLOCKED !in states("send-b"))
    }

    @Test
    fun `only the newest read position of a conversation is reported`() {
        val scheduler = WorkManagerSendScheduler(context)
        scheduler.enqueueRead("m1", "a")
        val first = workManager.getWorkInfosForUniqueWork("read-a").get().single()
        scheduler.enqueueRead("m2", "a")

        val second = workManager.getWorkInfosForUniqueWork("read-a").get().single { !it.state.isFinished }
        assertTrue(first.id != second.id)
        assertEquals(NetworkType.CONNECTED, second.constraints.requiredNetworkType)
    }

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
    fun `sign-out cancels everything`() {
        WorkManagerSendScheduler(context).enqueue("m1", "a")
        SyncWorker.enqueue(context)
        WorkManagerSendScheduler(context).enqueueRead("m1", "a")
        FcmRegistrationWorker.enqueue(context)
        RegisterDeviceWorker.enqueue(context, "fid")

        workManager.cancelAllWorkByTag(UserWork.TAG).result.get()

        for (name in listOf("send-a", "read-a", "sync", "register-fcm", "register-device")) {
            assertEquals(name, listOf(WorkInfo.State.CANCELLED), states(name))
        }
    }
}
