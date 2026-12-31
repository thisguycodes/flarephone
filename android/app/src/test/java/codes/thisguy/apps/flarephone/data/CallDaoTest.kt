package codes.thisguy.apps.flarephone.data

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

@RunWith(RobolectricTestRunner::class)
class CallDaoTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val calls = db.callDao()
    private val record = CallRecord(
        callId = "c1",
        telecomId = "telecom-1",
        lineId = "line1",
        direction = CallDirection.INBOUND,
        remoteNumber = "+12025550123",
        startedAt = 100,
        answeredAt = null,
        endedAt = null,
        endReason = null,
    )

    @After
    fun tearDown() = db.close()

    @Test
    fun `a call is found by its telecom id`() = runBlocking {
        calls.upsert(record)
        calls.upsert(record.copy(answeredAt = 150))

        assertEquals(record.copy(answeredAt = 150), calls.byTelecomId("telecom-1"))
        assertNull(calls.byTelecomId("other"))
    }

    @Test
    fun `only a call with an end has ended`() = runBlocking {
        assertFalse(calls.hasEnded("c1"))
        calls.upsert(record)
        assertFalse(calls.hasEnded("c1"))
        calls.upsert(record.copy(endedAt = 200))
        assertTrue(calls.hasEnded("c1"))
    }

    @Test
    fun `unanswered inbound calls are missed unless the user or another device dealt with them`() {
        listOf(CallEndReason.CALLER_CANCELLED, CallEndReason.TIMEOUT, CallEndReason.BUSY, CallEndReason.FAILED, null)
            .forEach { assertTrue("$it", record.copy(endReason = it).missed) }
        listOf(CallEndReason.DECLINED, CallEndReason.LOCAL_HANGUP, CallEndReason.ANSWERED_ELSEWHERE)
            .forEach { assertFalse("$it", record.copy(endReason = it).missed) }
    }
}
