package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.data.CallEnd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerTest {
    private val backend = FakeBackend()
    private val media = FakeMedia()
    private val log = FakeCallDao()
    private val notifications = FakeNotifications()
    private val host = FakeCallHost()
    private var ids = 0

    private fun TestScope.manager() = CallManager(
        backgroundScope, backend, { media }, log, notifications, host, { currentTime }, { "id${++ids}" },
    )

    private fun push(callId: String = "c1", from: String = "+12025550101") =
        QueueItem.CallStarted(callId, "line", CallDirection.INBOUND, from, startedAt = 7)

    private val CallManager.state get() = current.value!!.state.value

    /** Plays the part of CallService: Telecom adds the call. */
    private fun CallManager.attach(telecom: FakeTelecom = FakeTelecom()) = telecom.also {
        active!!.attachTelecom(it)
    }

    @Test
    fun `incoming push rings and starts the call service`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        val call = manager.state
        assertEquals(CallPhase.RINGING, call.phase)
        assertEquals("+12025550101", call.remoteNumber)
        assertEquals("Ada", call.displayName)
        assertEquals(CallDirection.INBOUND, call.direction)
        assertEquals(1, host.serviceStarts)
    }

    @Test
    fun `only an answer for the ringing call counts`() = runTest {
        val manager = manager()
        assertFalse(manager.answer("c1"))
        manager.onIncomingCall(push("c1"), "Ada")
        manager.active!!.hangup()
        assertFalse(manager.answer("c1"))

        // The answer button of the first call is pressed, or its intent replayed, while the next one rings.
        manager.onIncomingCall(push("c2"), "Ada")
        manager.attach()
        assertFalse(manager.answer("c1"))
        runCurrent()
        assertEquals(CallPhase.RINGING, manager.state.phase)

        assertTrue(manager.answer("c2"))
        runCurrent()
        assertFalse(manager.answer("c2"))
        assertEquals(CallPhase.CONNECTING, manager.state.phase)
        assertEquals(listOf("answerCall:c2/offer"), backend.log.filter { it.startsWith("answerCall") })
    }

    @Test
    fun `answered call whose screen never came up is logged as failed, not announced as missed`() = runTest {
        host.resumed.value = false
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        manager.answer("c1")
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS + 1)
        assertEquals(CallEndReason.FAILED, log.records.single().endReason)
        assertTrue(notifications.missed.isEmpty())
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `duplicate push for the same call is ignored`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.onIncomingCall(push(), "Ada")
        runCurrent()
        assertEquals(1, host.serviceStarts)
        assertEquals(1, backend.count("callEvents"))
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `push for a call that is already over stops ringing with the first event`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(CallPhase.ENDED, manager.state.phase)
        assertEquals(listOf("c1"), notifications.missed)
        assertEquals(CallEndReason.CALLER_CANCELLED, log.records.single().endReason)
    }

    @Test
    fun `redelivered push for a call that was just declined does not ring again`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        manager.active!!.hangup()
        manager.onIncomingCall(push(), "Ada")
        runCurrent()
        assertEquals(CallPhase.ENDED, manager.state.phase)
        assertEquals(1, host.serviceStarts)
        assertEquals(1, log.records.size)
    }

    @Test
    fun `call that failed after the user answered it is logged without a missed-call notification`() = runTest {
        media.failOffer = true
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        manager.answer("c1")
        runCurrent()
        assertEquals(CallEndReason.FAILED, log.records.single().endReason)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `outgoing call hung up while it is being placed is hung up and logged under its id`() = runTest {
        backend.placeGate = CompletableDeferred()
        val manager = manager()
        manager.placeCall("line", "+12025550102", "Bob")
        manager.attach()
        runCurrent()
        manager.active!!.hangup()
        runCurrent()
        assertEquals(listOf("id1"), log.records.map { it.callId })
        assertEquals("hangupCall:id1", backend.log.last())
    }

    @Test
    fun `outgoing call the backend refused is logged`() = runTest {
        backend.failures["placeCall"] = BackendException(400, "invalid_request", "bad number")
        val manager = manager()
        manager.placeCall("line", "+12025550102", "Bob")
        manager.attach()
        runCurrent()
        assertEquals(listOf("id1"), log.records.map { it.callId })
    }

    @Test
    fun `second incoming call is declined as busy and recorded as missed`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push("c1"), "Ada")
        manager.attach()
        manager.answer("c1")
        runCurrent()

        manager.onIncomingCall(push("c2", from = "+12025550109"), "Ada")
        runCurrent()

        assertTrue("hangupCall:c2/BUSY" in backend.log)
        assertEquals(listOf("c2"), notifications.missed)
        val record = log.records.single()
        assertEquals("c2", record.callId)
        assertEquals("+12025550109", record.remoteNumber)
        assertEquals(CallEndReason.BUSY, record.endReason)
        assertTrue(record.missed)
        // The first call is untouched.
        assertEquals("c1", manager.state.callId)
        assertEquals(CallPhase.CONNECTING, manager.state.phase)
        assertEquals(1, host.serviceStarts)
    }

    @Test
    fun `incoming call during an outgoing call is busy too`() = runTest {
        val manager = manager()
        manager.placeCall("line", "+12025550102", null)
        runCurrent()
        manager.onIncomingCall(push("c9"), "Ada")
        runCurrent()
        assertTrue("hangupCall:c9/BUSY" in backend.log)
        assertEquals(CallDirection.OUTBOUND, manager.state.direction)
    }

    @Test
    fun `second outgoing call is refused while one exists`() = runTest {
        val manager = manager()
        manager.placeCall("line", "+12025550102", null)
        manager.attach()
        manager.placeCall("line", "+12025550103", null)
        runCurrent()
        assertEquals(1, backend.count("placeCall"))
        assertEquals("+12025550102", manager.state.remoteNumber)
    }

    @Test
    fun `caller cancel is logged as missed with a notification and stays the latest call`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        advanceTimeBy(3_000)
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()

        assertEquals(CallPhase.ENDED, manager.state.phase)
        assertEquals(listOf("c1"), notifications.missed)
        val record = log.records.single()
        assertEquals("telecom-uuid", record.telecomId)
        assertEquals(7L, record.startedAt)
        assertEquals(3_000L, record.endedAt)
        assertNull(record.answeredAt)
        assertEquals(CallEndReason.CALLER_CANCELLED, record.endReason)

        assertNull(manager.active)
        assertEquals("c1", manager.state.callId)
    }

    @Test
    fun `a missed call that the queue brought first is not announced again`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        runCurrent()
        assertNotNull(log.end(CallEnd("c1", null, 9, CallEndReason.CALLER_CANCELLED), fromBackend = true))
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(CallPhase.ENDED, manager.state.phase)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `a missed call that ended here first is not announced by the queue again`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push("c1"), "Ada")
        manager.attach()
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(listOf("c1"), notifications.missed)
        assertNull(log.end(CallEnd("c1", null, 9, CallEndReason.CALLER_CANCELLED), fromBackend = true))

        // The own limit, without a word from the backend.
        backend.streamsBroken = true
        manager.onIncomingCall(push("c2"), "Ada")
        advanceTimeBy(CallSession.RING_LIMIT_MS + 1)
        assertEquals(listOf("c1", "c2"), notifications.missed)
        assertNull(log.end(CallEnd("c2", null, 9, CallEndReason.TIMEOUT), fromBackend = true))
    }

    @Test
    fun `a call is in the log from its start`() = runTest {
        val manager = manager()
        manager.placeCall("line", "+12025550102", null)
        runCurrent()
        assertEquals("id1" to null, log.started.single().let { it.callId to it.endReason })
        assertTrue(log.records.isEmpty())
    }

    @Test
    fun `what the queue says about a call stays when the ring limit ends it here`() = runTest {
        backend.streamsBroken = true
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        runCurrent()
        // Answered on another phone, and over.
        assertNull(log.end(CallEnd("c1", 3, 13, CallEndReason.REMOTE_HANGUP), fromBackend = true))
        val final = log.records.single()
        advanceTimeBy(CallSession.RING_LIMIT_MS + 1)
        assertEquals(CallEndReason.TIMEOUT, manager.state.endReason)
        assertEquals(listOf(final.copy(telecomId = "telecom-uuid")), log.records)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `answered elsewhere and declined calls raise no missed notification`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push("c1"), "Ada")
        runCurrent()
        backend.emit(ended(CallEndReason.ANSWERED_ELSEWHERE))
        runCurrent()
        manager.onIncomingCall(push("c2"), "Ada")
        manager.active!!.hangup()
        runCurrent()

        assertTrue(notifications.missed.isEmpty())
        assertEquals(listOf("c1", "c2"), log.records.map { it.callId })
        assertEquals(CallEndReason.DECLINED, log.records.last().endReason)
    }

    @Test
    fun `answered call is logged with answer time`() = runTest {
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.attach()
        manager.answer("c1")
        runCurrent()
        advanceTimeBy(1_000)
        backend.emit(connected)
        runCurrent()
        advanceTimeBy(5_000)
        manager.active!!.hangup()
        runCurrent()

        val record = log.records.single()
        assertEquals(1_000L, record.answeredAt)
        assertEquals(6_000L, record.endedAt)
        assertEquals(CallEndReason.LOCAL_HANGUP, record.endReason)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `incoming call without a call service is declined and announced as missed, once`() = runTest {
        host.allowService = false
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        manager.onIncomingCall(push(), "Ada")
        runCurrent()
        assertEquals(CallPhase.ENDED, manager.state.phase)
        assertEquals(listOf("c1"), notifications.missed)
        assertEquals("hangupCall:c1/FAILED", backend.log.last())
        assertEquals(1, backend.count("hangupCall"))
        assertTrue(log.records.single().missed)
    }

    @Test
    fun `outgoing call without a call service fails and is never placed`() = runTest {
        host.allowService = false
        val manager = manager()
        manager.placeCall("line", "+12025550102", null)
        runCurrent()
        assertEquals(CallEndReason.FAILED, manager.state.endReason)
        assertEquals(0, backend.count("placeCall"))
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `without a permission an incoming call is declined and announced as missed`() = runTest {
        host.ready = false
        val manager = manager()
        manager.onIncomingCall(push(), "Ada")
        runCurrent()
        assertNull(manager.current.value)
        assertEquals(0, host.serviceStarts)
        assertEquals(listOf("hangupCall:c1/FAILED"), backend.log)
        assertEquals(listOf("c1"), notifications.missed)
        assertTrue(log.records.single().missed)
        assertNull(log.end(CallEnd("c1", null, 9, CallEndReason.FAILED), fromBackend = true))
    }

    @Test
    fun `without a permission no call is placed`() = runTest {
        host.ready = false
        val manager = manager()
        manager.placeCall("line", "+12025550102", null)
        assertNull(manager.current.value)
        assertEquals(0, host.serviceStarts)
    }

    @Test
    fun `outgoing call is logged under the id it was placed with`() = runTest {
        val manager = manager()
        manager.placeCall("line", "+12025550102", "Bob")
        assertEquals(CallPhase.DIALING, manager.state.phase)
        assertEquals("id1", manager.state.callId)
        manager.attach()
        runCurrent()
        backend.emit(connected)
        runCurrent()
        manager.active!!.hangup()
        runCurrent()

        val record = log.records.single()
        assertEquals("id1", record.callId)
        assertEquals(CallDirection.OUTBOUND, record.direction)
        assertTrue(notifications.missed.isEmpty())
    }

}
