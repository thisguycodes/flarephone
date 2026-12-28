package codes.thisguy.apps.flarephone.data

import android.app.Application
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DefaultCallLogRepositoryTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val repository = DefaultCallLogRepository(db)
    private val record = CallRecord(
        callId = "c1",
        telecomId = "telecom-1",
        lineId = "line1",
        direction = CallDirection.INBOUND,
        remoteNumber = "+12025550123",
        displayName = "Local Name",
        startedAt = 100,
        answeredAt = null,
        endedAt = null,
        endReason = null,
    )

    @After
    fun tearDown() = db.close()

    @Test
    fun `a call is found by its telecom id`() = runBlocking {
        repository.upsert(record)
        repository.upsert(record.copy(answeredAt = 150))

        assertEquals(record.copy(answeredAt = 150), repository.findByTelecomId("telecom-1"))
        assertNull(repository.findByTelecomId("other"))
    }

    @Test
    fun `only a call with an end has ended`() = runBlocking {
        assertFalse(repository.hasEnded("c1"))
        repository.upsert(record)
        assertFalse(repository.hasEnded("c1"))
        repository.upsert(record.copy(endedAt = 200))
        assertTrue(repository.hasEnded("c1"))
    }

    @Test
    fun `unanswered inbound calls are missed unless the user or another device dealt with them`() {
        listOf(CallEndReason.CALLER_CANCELLED, CallEndReason.TIMEOUT, CallEndReason.BUSY, CallEndReason.FAILED, null)
            .forEach { assertTrue("$it", record.copy(endReason = it).missed) }
        listOf(CallEndReason.DECLINED, CallEndReason.LOCAL_HANGUP, CallEndReason.ANSWERED_ELSEWHERE)
            .forEach { assertFalse("$it", record.copy(endReason = it).missed) }
    }
}
