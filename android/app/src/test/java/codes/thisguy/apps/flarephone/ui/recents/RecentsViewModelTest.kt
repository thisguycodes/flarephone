package codes.thisguy.apps.flarephone.ui.recents

import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.CallEnd
import codes.thisguy.apps.flarephone.data.CallStart
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RecentsViewModelTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @Before
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    @Test
    fun `a call without an end shows only while this phone has it`() = runBlocking<Unit> {
        val current = MutableStateFlow<CallUiState?>(null)
        val viewModel = RecentsViewModel(db.callDao().observeAll(), current, FakeContactNames())
        suspend fun await(vararg ids: String) =
            withTimeout(5_000) { viewModel.calls.first { calls -> calls?.map { it.record.callId } == ids.toList() } }

        listOf("over", "lost", "live").forEachIndexed { at, id ->
            db.callDao().insertStart(CallStart(id, null, "line1", CallDirection.OUTBOUND, "+12025550123", startedAt = at.toLong()))
        }
        db.callDao().insertEnd(CallEnd("over", null, 9, CallEndReason.BUSY))
        await("over")
        current.value = CallUiState("live", CallDirection.OUTBOUND, "line1", "+12025550123", null, CallPhase.DIALING)
        await("live", "over")
        current.value = null
        await("over")
        db.callDao().insertEnd(CallEnd("live", null, 9, CallEndReason.BUSY))
        await("live", "over")
    }
}
