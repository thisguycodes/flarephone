package codes.thisguy.apps.flarephone.data

import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import kotlinx.coroutines.flow.first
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
    private val start = CallStart("c1", telecomId = null, "line1", CallDirection.INBOUND, "+12025550123", startedAt = 100)
    private val end = CallEnd("c1", answeredAt = null, endedAt = 130, CallEndReason.TIMEOUT)
    private val record = CallRecord(
        "c1", telecomId = null, "line1", CallDirection.INBOUND, "+12025550123", startedAt = 100, answeredAt = null, endedAt = 130,
        CallEndReason.TIMEOUT,
    )

    @After
    fun tearDown() = db.close()

    @Test
    fun `a call is found by its telecom id`() = runBlocking {
        calls.insertStart(start)
        calls.setTelecomId("c1", "telecom-1")
        calls.insertStart(start.copy(remoteNumber = "+1"))

        assertEquals(start.copy(telecomId = "telecom-1"), calls.byTelecomId("telecom-1"))
        assertNull(calls.byTelecomId("other"))
    }

    @Test
    fun `start and end make one call, in either order, and an end alone none`() = runBlocking {
        calls.insertStart(start)
        assertEquals(listOf(record.copy(endedAt = null, endReason = null)), calls.all())
        assertFalse(calls.ends().any { it.callId == "c1" })
        calls.insertEnd(end)
        assertEquals(listOf(record), calls.all())

        calls.insertEnd(end.copy(callId = "c2"))
        assertEquals(listOf(record), calls.all())
        assertTrue(calls.ends().any { it.callId == "c2" })
        calls.insertStart(start.copy(callId = "c2", startedAt = 110))
        assertEquals(listOf(record, record.copy(callId = "c2", startedAt = 110)), calls.all())
        assertEquals(calls.all().reversed(), calls.observeAll().first())
    }

    @Test
    fun `only the first end tells that the call was missed, and the backend's stays`() = runBlocking {
        val backends = end.copy(answeredAt = 110, endReason = CallEndReason.REMOTE_HANGUP)
        calls.insertStart(start)
        assertEquals(record, calls.end(end, fromBackend = false))
        assertNull(calls.end(end, fromBackend = true))
        assertNull(calls.end(backends, fromBackend = true))
        assertNull(calls.end(end, fromBackend = false))
        assertEquals(record.copy(answeredAt = 110, endReason = CallEndReason.REMOTE_HANGUP), calls.byId("c1"))

        calls.insertStart(start.copy(callId = "c2"))
        assertNull(calls.end(backends.copy(callId = "c2"), fromBackend = true))
        assertNull(calls.end(end.copy(callId = "without a start"), fromBackend = true))
    }

    @Test
    fun `unanswered inbound calls are missed unless the user or another device dealt with them`() {
        listOf(CallEndReason.CALLER_CANCELLED, CallEndReason.TIMEOUT, CallEndReason.BUSY, CallEndReason.FAILED, CallEndReason.UNKNOWN)
            .forEach { assertTrue("$it", record.copy(endReason = it).missed) }
        listOf(CallEndReason.DECLINED, CallEndReason.LOCAL_HANGUP, CallEndReason.ANSWERED_ELSEWHERE, null)
            .forEach { assertFalse("$it", record.copy(endReason = it).missed) }
    }
}
