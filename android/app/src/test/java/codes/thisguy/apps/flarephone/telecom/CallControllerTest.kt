package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.PushPayload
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
class CallControllerTest {
    private val backend = FakeBackend()
    private val media = FakeMedia()
    private val callLog = FakeCallLog()
    private val notifications = FakeNotifications()
    private val screen = FakeCallScreen()
    private val host = object : CallHost, CallScreenHost by screen {
        var ready = true
        var allowService = true
        var serviceStarts = 0
        val tones = mutableListOf<Char>()
        override fun isReady() = ready
        override fun startCallService(): Boolean {
            serviceStarts++
            return allowService
        }
        override fun playDtmfTone(digit: Char) {
            tones += digit
        }
    }
    private var ids = 0

    private fun TestScope.controller() = CallController(
        backgroundScope, backend, { media }, callLog, notifications, host, { currentTime }, { "id${++ids}" },
    )

    private fun push(callId: String = "c1", from: String = "+12025550101", ttlMs: Long = 30_000) =
        PushPayload.IncomingCall(callId, "u1", "line", from, "Ada", ttlMs)

    /** Plays the part of CallService: Telecom adds the call. */
    private fun CallController.attach(telecom: FakeTelecom = FakeTelecom()) = telecom.also {
        activeSession!!.attachTelecom(it)
    }

    @Test
    fun `incoming push rings and starts the call service`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        val call = controller.call.value!!
        assertEquals(CallPhase.RINGING, call.phase)
        assertEquals("+12025550101", call.remoteNumber)
        assertEquals("Ada", call.displayName)
        assertEquals(CallDirection.INBOUND, call.direction)
        assertEquals(1, host.serviceStarts)
    }

    @Test
    fun `only an answer for the ringing call counts`() = runTest {
        val controller = controller()
        assertFalse(controller.answer("c1"))
        controller.onIncomingCallPush(push("c1"))
        controller.decline()
        assertFalse(controller.answer("c1"))

        // The answer button of the first call is pressed, or its intent replayed, while the next one rings.
        controller.onIncomingCallPush(push("c2"))
        controller.attach()
        assertFalse(controller.answer("c1"))
        runCurrent()
        assertEquals(CallPhase.RINGING, controller.call.value!!.phase)

        assertTrue(controller.answer("c2"))
        runCurrent()
        assertFalse(controller.answer("c2"))
        assertEquals(CallPhase.CONNECTING, controller.call.value!!.phase)
        assertEquals(listOf("answerCall:c2"), backend.log.filter { it.startsWith("answerCall") })
    }

    @Test
    fun `answered call whose screen never came up is logged as failed, not announced as missed`() = runTest {
        screen.resumed.value = false
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        controller.answer("c1")
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS + 1)
        assertEquals(CallEndReason.FAILED, callLog.records.single().endReason)
        assertTrue(notifications.missed.isEmpty())
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `duplicate push for the same call is ignored`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.onIncomingCallPush(push())
        runCurrent()
        assertEquals(1, host.serviceStarts)
        assertEquals(1, backend.count("callEvents"))
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `push for a call that is already over stops ringing with the first event`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(CallPhase.ENDED, controller.call.value!!.phase)
        assertEquals(listOf("c1"), notifications.missed)
        assertEquals(CallEndReason.CALLER_CANCELLED, callLog.records.single().endReason)
    }

    @Test
    fun `redelivered push for a call that was just declined does not ring again`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        controller.decline()
        controller.onIncomingCallPush(push())
        runCurrent()
        assertEquals(CallPhase.ENDED, controller.call.value!!.phase)
        assertEquals(1, host.serviceStarts)
        assertEquals(1, callLog.records.size)
    }

    @Test
    fun `call rings for the ttl from the arrival of the push`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push(ttlMs = 25_000))
        runCurrent()
        assertEquals(CallPhase.RINGING, controller.call.value!!.phase)
        advanceTimeBy(24_999)
        assertEquals(CallPhase.RINGING, controller.call.value!!.phase)
        advanceTimeBy(2)
        assertEquals(CallEndReason.TIMEOUT, controller.call.value!!.endReason)
    }

    @Test
    fun `call that failed after the user answered it is logged without a missed-call notification`() = runTest {
        media.failOffer = true
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        controller.answer("c1")
        runCurrent()
        assertEquals(CallEndReason.FAILED, callLog.records.single().endReason)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `outgoing call hung up while it is being placed is hung up and logged under its id`() = runTest {
        backend.placeGate = CompletableDeferred()
        val controller = controller()
        controller.placeCall("line", "+12025550102", "Bob")
        controller.attach()
        runCurrent()
        controller.hangup()
        runCurrent()
        assertEquals(listOf("id1"), callLog.records.map { it.callId })
        assertEquals("hangupCall:id1", backend.log.last())
    }

    @Test
    fun `outgoing call the backend refused is logged`() = runTest {
        backend.failures["placeCall"] = BackendException(400, "invalid_request", "bad number")
        val controller = controller()
        controller.placeCall("line", "+12025550102", "Bob")
        controller.attach()
        runCurrent()
        assertEquals(listOf("id1"), callLog.records.map { it.callId })
    }

    @Test
    fun `second incoming call is declined as busy and recorded as missed`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push("c1"))
        controller.attach()
        controller.answer("c1")
        runCurrent()

        controller.onIncomingCallPush(push("c2", from = "+12025550109"))
        runCurrent()

        assertTrue("declineCall:c2/BUSY" in backend.log)
        assertEquals(listOf("c2"), notifications.missed)
        val record = callLog.records.single()
        assertEquals("c2", record.callId)
        assertEquals("+12025550109", record.remoteNumber)
        assertEquals(CallEndReason.BUSY, record.endReason)
        assertTrue(record.missed)
        // The first call is untouched.
        assertEquals("c1", controller.call.value!!.callId)
        assertEquals(CallPhase.CONNECTING, controller.call.value!!.phase)
        assertEquals(1, host.serviceStarts)
    }

    @Test
    fun `incoming call during an outgoing call is busy too`() = runTest {
        val controller = controller()
        controller.placeCall("line", "+12025550102", null)
        runCurrent()
        controller.onIncomingCallPush(push("c9"))
        runCurrent()
        assertTrue("declineCall:c9/BUSY" in backend.log)
        assertEquals(CallDirection.OUTBOUND, controller.call.value!!.direction)
    }

    @Test
    fun `second outgoing call is refused while one exists`() = runTest {
        val controller = controller()
        controller.placeCall("line", "+12025550102", null)
        controller.attach()
        controller.placeCall("line", "+12025550103", null)
        runCurrent()
        assertEquals(1, backend.count("placeCall"))
        assertEquals("+12025550102", controller.call.value!!.remoteNumber)
    }

    @Test
    fun `caller cancel is logged as missed with a notification and clears after the linger`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        advanceTimeBy(3_000)
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()

        assertEquals(CallPhase.ENDED, controller.call.value!!.phase)
        assertEquals(listOf("c1"), notifications.missed)
        val record = callLog.records.single()
        assertEquals("telecom-uuid", record.telecomId)
        assertEquals(0L, record.startedAt)
        assertEquals(3_000L, record.endedAt)
        assertNull(record.answeredAt)
        assertEquals(CallEndReason.CALLER_CANCELLED, record.endReason)

        advanceTimeBy(CallController.ENDED_LINGER_MS - 1)
        assertNotNull(controller.call.value)
        advanceTimeBy(2)
        assertNull(controller.call.value)
        assertNull(controller.activeSession)
    }

    @Test
    fun `answered elsewhere and declined calls raise no missed notification`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push("c1"))
        runCurrent()
        backend.emit(ended(CallEndReason.ANSWERED_ELSEWHERE))
        runCurrent()
        controller.onIncomingCallPush(push("c2"))
        controller.decline()
        runCurrent()

        assertTrue(notifications.missed.isEmpty())
        assertEquals(listOf("c1", "c2"), callLog.records.map { it.callId })
        assertEquals(CallEndReason.DECLINED, callLog.records.last().endReason)
    }

    @Test
    fun `new call during the ended linger replaces the ended one and is not cleared by it`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push("c1"))
        controller.decline()
        runCurrent()
        controller.onIncomingCallPush(push("c2"))
        advanceTimeBy(CallController.ENDED_LINGER_MS + 1)
        assertEquals("c2", controller.call.value!!.callId)
        assertEquals(CallPhase.RINGING, controller.call.value!!.phase)
    }

    @Test
    fun `answered call is logged with answer time`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        controller.answer("c1")
        runCurrent()
        advanceTimeBy(1_000)
        backend.emit(connected)
        runCurrent()
        advanceTimeBy(5_000)
        controller.hangup()
        runCurrent()

        val record = callLog.records.single()
        assertEquals(1_000L, record.answeredAt)
        assertEquals(6_000L, record.endedAt)
        assertEquals(CallEndReason.LOCAL_HANGUP, record.endReason)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `incoming call without a call service is declined and announced as missed, once`() = runTest {
        host.allowService = false
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.onIncomingCallPush(push())
        runCurrent()
        assertEquals(CallPhase.ENDED, controller.call.value!!.phase)
        assertEquals(listOf("c1"), notifications.missed)
        assertEquals("declineCall:c1/FAILED", backend.log.last())
        assertEquals(1, backend.count("declineCall"))
        assertTrue(callLog.records.single().missed)
    }

    @Test
    fun `outgoing call without a call service fails and is never placed`() = runTest {
        host.allowService = false
        val controller = controller()
        controller.placeCall("line", "+12025550102", null)
        runCurrent()
        assertEquals(CallEndReason.FAILED, controller.call.value!!.endReason)
        assertEquals(0, backend.count("placeCall"))
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `without complete setup an incoming call is declined and announced as missed`() = runTest {
        host.ready = false
        val controller = controller()
        controller.onIncomingCallPush(push())
        runCurrent()
        assertNull(controller.call.value)
        assertEquals(0, host.serviceStarts)
        assertEquals(listOf("declineCall:c1/FAILED"), backend.log)
        assertEquals(listOf("c1"), notifications.missed)
        assertTrue(callLog.records.single().missed)
    }

    @Test
    fun `without complete setup no call is placed`() = runTest {
        host.ready = false
        val controller = controller()
        controller.placeCall("line", "+12025550102", null)
        assertNull(controller.call.value)
        assertEquals(0, host.serviceStarts)
    }

    @Test
    fun `endCall returns after the backend was told and the call was logged`() = runTest {
        val controller = controller()
        controller.endCall()
        assertTrue(backend.log.isEmpty())

        controller.onIncomingCallPush(push("c1"))
        controller.attach()
        controller.answer("c1")
        runCurrent()
        controller.endCall()
        assertNull(controller.activeSession)
        assertEquals(1, backend.count("hangupCall"))
        assertEquals("c1", callLog.records.single().callId)
    }

    @Test
    fun `outgoing call is logged under the id it was placed with`() = runTest {
        val controller = controller()
        controller.placeCall("line", "+12025550102", "Bob")
        assertEquals(CallPhase.DIALING, controller.call.value!!.phase)
        assertEquals("id1", controller.call.value!!.callId)
        controller.attach()
        runCurrent()
        backend.emit(connected)
        runCurrent()
        controller.hangup()
        runCurrent()

        val record = callLog.records.single()
        assertEquals("id1", record.callId)
        assertEquals(CallDirection.OUTBOUND, record.direction)
        assertEquals("Bob", record.displayName)
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `dtmf plays a local tone only during an active call`() = runTest {
        val controller = controller()
        controller.onIncomingCallPush(push())
        controller.attach()
        controller.sendDtmf("1")
        controller.answer("c1")
        runCurrent()
        backend.emit(connected)
        runCurrent()
        controller.sendDtmf("7")
        runCurrent()
        assertEquals(listOf('7'), host.tones)
        assertEquals(1, backend.count("sendDtmf"))
    }

    @Test
    fun `blank number or line is not dialled`() = runTest {
        val controller = controller()
        controller.placeCall("line", " ", null)
        controller.placeCall("", "+12025550102", null)
        assertNull(controller.call.value)
        assertEquals(0, host.serviceStarts)
    }
}
