package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallSessionTest {
    private val backend = FakeBackend()
    private val media = FakeMedia()
    private val telecom = FakeTelecom()
    private val screen = FakeCallHost()
    private var mediaCreated = 0

    private fun TestScope.session(direction: CallDirection, number: String, phase: CallPhase, attach: Boolean) =
        CallSession(
            CallUiState("c1", direction, "line", number, null, phase), backend,
            { mediaCreated++; media }, screen, backgroundScope, { currentTime },
        ).also {
            it.start()
            if (attach) it.attachTelecom(telecom)
        }

    private fun TestScope.incoming(attach: Boolean = true) =
        session(CallDirection.INBOUND, "+12025550101", CallPhase.RINGING, attach)

    private fun TestScope.outgoing(attach: Boolean = true) =
        session(CallDirection.OUTBOUND, "+12025550102", CallPhase.DIALING, attach)

    /** An answered, connected inbound call. */
    private fun TestScope.activeCall(): CallSession = incoming().also {
        it.answer()
        runCurrent()
        backend.emit(connected)
        runCurrent()
        assertEquals(CallPhase.ACTIVE, it.phase)
    }

    private val CallSession.phase get() = state.value.phase
    private val CallSession.endReason get() = state.value.endReason

    // ---- Incoming -------------------------------------------------------------------------------

    @Test
    fun `incoming call rings with the event stream open and no media`() = runTest {
        val session = incoming()
        runCurrent()
        assertEquals(CallPhase.RINGING, session.phase)
        assertEquals("telecom-uuid", session.telecomId)
        assertEquals(listOf("callEvents:c1"), backend.log)
        assertEquals(0, mediaCreated)
    }

    @Test
    fun `answer sends the offer to the backend and becomes active when connected`() = runTest {
        val session = incoming()
        session.answer()
        runCurrent()

        assertEquals(listOf("answer"), telecom.log)
        assertEquals(CallPhase.CONNECTING, session.phase)
        assertEquals(listOf("createPublishOffer", "setPublishAnswer:answer-for-offer"), media.log)
        assertEquals(listOf("callEvents:c1", "answerCall:c1/offer"), backend.log)
        assertNull(session.state.value.connectedAt)

        advanceTimeBy(1_000)
        backend.emit(connected)
        runCurrent()
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertEquals(1_000L, session.state.value.connectedAt)

        backend.emit(CallEvent.MediaOffer("remote-offer"))
        runCurrent()
        assertTrue("acceptRemoteOffer:remote-offer" in media.log)
        assertTrue("answerMedia:answer-to-remote-offer" in backend.log)
        assertEquals(1, mediaCreated)
        // Inbound calls are activated by answer(), never by setActive().
        assertEquals(listOf("answer"), telecom.log)
    }

    @Test
    fun `answer waits for telecom to add the call`() = runTest {
        val session = incoming(attach = false)
        session.answer()
        runCurrent()
        // The ringing stops at once, but nothing else happens yet.
        assertEquals(CallPhase.CONNECTING, session.phase)
        assertEquals(0, screen.microphoneRequests)
        assertEquals(0, mediaCreated)
        session.attachTelecom(telecom)
        runCurrent()
        assertEquals(listOf("answer"), telecom.log)
        assertEquals(CallPhase.CONNECTING, session.phase)
    }

    @Test
    fun `answer refused by telecom fails the call and hangs up`() = runTest {
        telecom.grant = false
        val session = incoming()
        session.answer()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals("hangupCall:c1/FAILED", backend.log.last())
        assertEquals(0, backend.count("answerCall"))
        assertEquals(0, mediaCreated)
    }

    @Test
    fun `answer goes nowhere before the call screen is resumed`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        assertTrue(session.answer())
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS - 1)
        assertEquals(CallPhase.CONNECTING, session.phase)
        assertTrue(telecom.log.isEmpty())
        assertEquals(listOf("callEvents:c1"), backend.log)
        assertEquals(0, mediaCreated)

        screen.resumed.value = true
        runCurrent()
        assertEquals(listOf("answer"), telecom.log)
        assertEquals(1, backend.count("answerCall"))
        // The limit does not reach into the connected call.
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS)
        assertEquals(CallPhase.CONNECTING, session.phase)
    }

    @Test
    fun `answer fails cleanly when the call screen does not come up`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        session.answer()
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS + 1)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(listOf("disconnect:LOCAL"), telecom.log)
        assertEquals(listOf("callEvents:c1", "hangupCall:c1/FAILED"), backend.log)
        assertEquals(0, mediaCreated)

        screen.resumed.value = true
        runCurrent()
        assertEquals(0, screen.microphoneRequests)
    }

    @Test
    fun `answer fails cleanly when android refuses the microphone`() = runTest {
        screen.grant = false
        val session = incoming()
        session.answer()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(listOf("disconnect:LOCAL"), telecom.log)
        assertEquals(listOf("callEvents:c1", "hangupCall:c1/FAILED"), backend.log)
        assertEquals(0, mediaCreated)
    }

    @Test
    fun `caller hanging up while the call screen opens ends the call`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        session.answer()
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(CallEndReason.CALLER_CANCELLED, session.endReason)
        screen.resumed.value = true
        runCurrent()
        assertEquals(0, screen.microphoneRequests)
        assertEquals(0, backend.count("answerCall"))
    }

    @Test
    fun `a second answer changes nothing`() = runTest {
        val session = incoming()
        assertTrue(session.answer())
        assertFalse(session.answer())
        runCurrent()
        assertEquals(listOf("answer"), telecom.log)
        assertEquals(1, backend.count("answerCall"))
    }

    @Test
    fun `ringing call telecom does not take is hung up as failed`() = runTest {
        val session = incoming(attach = false)
        session.fail()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals("hangupCall:c1/FAILED", backend.log.last())
    }

    @Test
    fun `event stream stops the ringing when the caller cancels`() = runTest {
        val session = incoming()
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        assertEquals(CallEndReason.CALLER_CANCELLED, session.endReason)
        assertEquals(listOf("disconnect:MISSED"), telecom.log)
    }

    @Test
    fun `unreachable backend while ringing does not end the call before the ring timeout`() = runTest {
        backend.streamsBroken = true
        val session = incoming()
        advanceTimeBy(CallSession.STREAM_LOSS_LIMIT_MS + 5_000)
        assertEquals(CallPhase.RINGING, session.phase)
        advanceTimeBy(30_000)
        assertEquals(CallEndReason.TIMEOUT, session.endReason)
    }

    @Test
    fun `stream lost while ringing counts against the call only from the answer on`() = runTest {
        backend.streamsBroken = true
        val session = incoming()
        advanceTimeBy(20_000)
        session.answer()
        advanceTimeBy(CallSession.STREAM_LOSS_LIMIT_MS - 1)
        assertEquals(CallPhase.CONNECTING, session.phase)
        advanceTimeBy(2)
        assertEquals(CallEndReason.FAILED, session.endReason)
    }

    @Test
    fun `answer from another telecom surface connects without answering telecom again`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        session.onTelecomAnswer()
        // Opened before the callback returns: only then does Android allow it from the background.
        assertEquals(1, screen.shown)
        runCurrent()
        assertEquals(CallPhase.CONNECTING, session.phase)
        assertEquals(0, mediaCreated)
        assertEquals(0, backend.count("answerCall"))

        screen.resumed.value = true
        runCurrent()
        assertTrue(telecom.log.isEmpty())
        assertEquals(1, backend.count("answerCall"))
    }

    @Test
    fun `answer from telecom fails cleanly when the call screen does not come up`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        session.onTelecomAnswer()
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS + 1)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(listOf("disconnect:LOCAL"), telecom.log)
        assertEquals(1, backend.count("hangupCall"))
        assertEquals(0, backend.count("answerCall"))
    }

    @Test
    fun `telecom answering while the screen opens for an answer in the app is not answered twice`() = runTest {
        screen.resumed.value = false
        val session = incoming()
        session.answer()
        runCurrent()
        session.onTelecomAnswer()
        screen.resumed.value = true
        runCurrent()
        assertEquals(0, screen.shown)
        assertTrue(telecom.log.isEmpty())
        assertEquals(1, backend.count("answerCall"))
    }

    @Test
    fun `decline rejects on backend and telecom`() = runTest {
        val session = incoming()
        session.hangup()
        runCurrent()
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.DECLINED, session.endReason)
        assertEquals(listOf("hangupCall:c1/DECLINED"), backend.log.filter { it.startsWith("hangupCall") })
        assertEquals(listOf("disconnect:REJECTED"), telecom.log)
    }

    @Test
    fun `answer on another device ends ringing without missed cause`() = runTest {
        val session = incoming()
        runCurrent()
        backend.emit(ended(CallEndReason.ANSWERED_ELSEWHERE))
        runCurrent()
        assertEquals(CallEndReason.ANSWERED_ELSEWHERE, session.endReason)
        assertEquals(listOf("disconnect:REMOTE"), telecom.log)
        assertEquals(0, backend.count("hangupCall"))
    }

    @Test
    fun `ringing expires locally after the ring timeout`() = runTest {
        val session = incoming()
        advanceTimeBy(29_999)
        assertEquals(CallPhase.RINGING, session.phase)
        advanceTimeBy(2)
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.TIMEOUT, session.endReason)
        assertEquals(30_000L, session.endedAt)
        assertEquals(listOf("disconnect:MISSED"), telecom.log)
        assertEquals(listOf("callEvents:c1"), backend.log)
    }

    @Test
    fun `answering does not expire the call`() = runTest {
        val session = incoming()
        advanceTimeBy(29_000)
        session.answer()
        advanceTimeBy(6_000)
        assertEquals(CallPhase.CONNECTING, session.phase)
    }

    @Test
    fun `call_gone on answer ends the call here and leaves it to the device that answered it`() = runTest {
        backend.failures["answerCall"] = callGone()
        val session = incoming()
        session.answer()
        runCurrent()
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.UNKNOWN, session.endReason)
        assertTrue(media.closed)
        // Telecom already answered, so the call ends as a remote disconnect.
        assertEquals(listOf("answer", "disconnect:REMOTE"), telecom.log)
        assertEquals(1, backend.count("answerCall"))
        assertEquals(0, backend.count("hangupCall"))
    }

    @Test
    fun `call_gone on the answer to a media offer ends the call without a hangup`() = runTest {
        val session = activeCall()
        backend.failures["answerMedia"] = callGone()
        backend.emit(CallEvent.MediaOffer("remote-offer"))
        runCurrent()
        assertEquals(CallEndReason.UNKNOWN, session.endReason)
        assertEquals(1, backend.count("answerMedia"))
        assertEquals(0, backend.count("hangupCall"))
    }

    @Test
    fun `media setup failure after the user answered tells the backend so the caller stops ringing`() = runTest {
        media.failOffer = true
        val session = incoming()
        session.answer()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertTrue(session.answered)
        assertEquals(0, backend.count("answerCall"))
        assertEquals(1, backend.count("hangupCall"))
        assertEquals(listOf("answer", "disconnect:LOCAL"), telecom.log)
    }

    @Test
    fun `answer without a definite response is retried, then fails and hangs up`() = runTest {
        backend.failures["answerCall"] = networkError()
        val session = incoming()
        session.answer()
        advanceTimeBy(CallSession.RETRY_MS + 1)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(CallSession.ATTEMPTS, backend.count("answerCall"))
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `answer whose response was lost is repeated and continues`() = runTest {
        backend.failTimes["answerCall"] = 1
        val session = incoming()
        session.answer()
        advanceTimeBy(CallSession.RETRY_MS + 1)
        assertEquals(CallPhase.CONNECTING, session.phase)
        assertEquals(listOf("answerCall:c1/offer", "answerCall:c1/offer"), backend.log.takeLast(2))
        assertEquals("setPublishAnswer:answer-for-offer", media.log.last())
        assertEquals(0, backend.count("hangupCall"))
    }

    // ---- Outgoing -------------------------------------------------------------------------------

    @Test
    fun `outgoing call dials with its offer and activates on connected`() = runTest {
        val session = outgoing()
        assertEquals(CallPhase.DIALING, session.phase)
        runCurrent()

        assertEquals(listOf("c1"), backend.placedIds)
        assertEquals(listOf("placeCall:+12025550102/offer", "callEvents:c1"), backend.log)
        assertEquals(listOf("createPublishOffer", "setPublishAnswer:answer-for-offer"), media.log)
        assertEquals(CallPhase.DIALING, session.phase)
        assertTrue(telecom.log.isEmpty())

        backend.emit(connected)
        runCurrent()
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertEquals(listOf("setActive"), telecom.log)
        assertTrue(media.micEnabled)
    }

    @Test
    fun `outgoing call is placed only once telecom has accepted it`() = runTest {
        val session = outgoing(attach = false)
        runCurrent()
        assertEquals(CallPhase.DIALING, session.phase)
        assertEquals(0, backend.count("placeCall"))

        session.attachTelecom(telecom)
        runCurrent()
        assertEquals(1, backend.count("placeCall"))
    }

    @Test
    fun `outgoing call is placed only once the call screen is resumed`() = runTest {
        screen.resumed.value = false
        val session = outgoing()
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS - 1)
        assertEquals(CallPhase.DIALING, session.phase)
        assertEquals(0, backend.count("placeCall"))

        screen.resumed.value = true
        runCurrent()
        assertEquals(1, backend.count("placeCall"))
    }

    @Test
    fun `outgoing call without media is never placed`() = runTest {
        media.failOffer = true
        val session = outgoing()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(0, backend.count("placeCall"))
    }

    @Test
    fun `outgoing call without the call screen or the microphone fails and is never placed`() = runTest {
        screen.resumed.value = false
        val unseen = outgoing()
        advanceTimeBy(CallSession.MICROPHONE_LIMIT_MS + 1)
        assertEquals(CallEndReason.FAILED, unseen.endReason)

        screen.resumed.value = true
        screen.grant = false
        val refused = outgoing()
        runCurrent()
        assertEquals(CallEndReason.FAILED, refused.endReason)
        assertEquals(listOf("disconnect:LOCAL", "disconnect:LOCAL"), telecom.log)
        assertEquals(0, backend.count("placeCall"))
        assertEquals(0, mediaCreated)
    }

    @Test
    fun `outgoing call telecom does not take fails and is never placed`() = runTest {
        val session = outgoing(attach = false)
        session.fail()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(0, backend.count("placeCall"))
    }

    @Test
    fun `connected outgoing call telecom does not activate fails`() = runTest {
        val session = outgoing()
        runCurrent()
        telecom.grant = false
        backend.emit(connected)
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `outgoing call rejected as busy by the backend`() = runTest {
        backend.failures["placeCall"] = BackendException(409, "line_busy", "busy")
        val session = outgoing()
        runCurrent()
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.BUSY, session.endReason)
        assertEquals(listOf("disconnect:REMOTE"), telecom.log)
        assertEquals(0, backend.count("hangupCall"))
    }

    @Test
    fun `outgoing call to a busy callee`() = runTest {
        val session = outgoing()
        runCurrent()
        backend.emit(ended(CallEndReason.BUSY))
        runCurrent()
        assertEquals(CallEndReason.BUSY, session.endReason)
        assertEquals(listOf("disconnect:REMOTE"), telecom.log)
        assertTrue(media.closed)
    }

    @Test
    fun `outgoing placement that fails is not retried, and hung up in case the call exists`() = runTest {
        // Refused, or accepted with a body this build cannot read.
        for (error in listOf(BackendException(400, "invalid_request", "bad number"), BackendException(0, "invalid_response", ""))) {
            backend.log.clear()
            telecom.log.clear()
            backend.failures["placeCall"] = error
            val session = outgoing()
            runCurrent()
            assertEquals(CallEndReason.FAILED, session.endReason)
            assertEquals(listOf("disconnect:LOCAL"), telecom.log)
            assertEquals(1, backend.count("placeCall"))
            assertEquals(1, backend.count("hangupCall"))
        }
    }

    @Test
    fun `placement without a definite answer is retried under the same id`() = runTest {
        backend.failTimes["placeCall"] = 2
        val session = outgoing()
        advanceTimeBy(5_000)
        assertEquals(CallPhase.DIALING, session.phase)
        assertEquals(listOf("c1", "c1", "c1"), backend.placedIds)
    }

    @Test
    fun `placement that never got an answer fails and the possible call is hung up`() = runTest {
        backend.failures["placeCall"] = networkError()
        val session = outgoing()
        advanceTimeBy(5_000)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(CallSession.PLACE_ATTEMPTS, backend.count("placeCall"))
        assertEquals("hangupCall:c1/FAILED", backend.log.last())
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `hangup while the call is still being placed is sent at once`() = runTest {
        backend.placeGate = CompletableDeferred()
        val session = outgoing()
        runCurrent()
        session.hangup()
        runCurrent()
        assertEquals(CallEndReason.LOCAL_HANGUP, session.endReason)
        assertEquals("hangupCall:c1", backend.log.last())
        assertTrue(media.closed)
        backend.placeGate!!.complete(Unit)
        runCurrent()
        assertEquals(0, backend.count("placeCall"))
    }

    // ---- In call --------------------------------------------------------------------------------

    @Test
    fun `local hangup`() = runTest {
        val session = activeCall()
        session.hangup()
        runCurrent()
        assertEquals(CallEndReason.LOCAL_HANGUP, session.endReason)
        assertEquals("hangupCall:c1", backend.log.last())
        assertEquals("disconnect:LOCAL", telecom.log.last())
        assertTrue(media.closed)
    }

    @Test
    fun `remote hangup`() = runTest {
        val session = activeCall()
        backend.emit(ended(CallEndReason.REMOTE_HANGUP))
        runCurrent()
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.REMOTE_HANGUP, session.endReason)
        assertEquals("disconnect:REMOTE", telecom.log.last())
        assertEquals(0, backend.count("hangupCall"))
        assertTrue(media.closed)
    }

    @Test
    fun `telecom disconnect hangs up without disconnecting telecom again`() = runTest {
        val session = activeCall()
        session.onTelecomDisconnect()
        runCurrent()
        assertEquals(CallEndReason.LOCAL_HANGUP, session.endReason)
        assertEquals(1, backend.count("hangupCall"))
        assertEquals(listOf("answer"), telecom.log)
    }

    @Test
    fun `telecom disconnect while ringing declines`() = runTest {
        val session = incoming()
        session.onTelecomDisconnect()
        runCurrent()
        assertEquals(CallEndReason.DECLINED, session.endReason)
        assertEquals(listOf("hangupCall:c1/DECLINED"), backend.log.filter { it.startsWith("hangupCall") })
        assertTrue(telecom.log.isEmpty())
    }

    @Test
    fun `telecom dropping a live call fails it and hangs up`() = runTest {
        val session = activeCall()
        session.fail()
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(1, backend.count("hangupCall"))
    }

    @Test
    fun `hold through telecom set inactive and resume through set active`() = runTest {
        val session = activeCall()
        session.onTelecomHeld(true)
        // Mic and playback are off before the callback returns.
        assertTrue(session.state.value.held)
        assertFalse(media.micEnabled)
        assertFalse(media.remoteEnabled)

        session.onTelecomHeld(false)
        assertFalse(session.state.value.held)
        assertTrue(media.micEnabled)
        assertTrue(media.remoteEnabled)
        runCurrent()
        assertEquals(listOf("answer"), telecom.log)
    }

    @Test
    fun `user hold and resume go through telecom`() = runTest {
        val session = activeCall()
        session.setHeld(true)
        runCurrent()
        assertTrue(session.state.value.held)
        assertEquals("setInactive", telecom.log.last())

        session.setHeld(false)
        runCurrent()
        assertFalse(session.state.value.held)
        assertEquals("setActive", telecom.log.last())
    }

    @Test
    fun `resume refused by telecom stays held`() = runTest {
        val session = activeCall()
        session.setHeld(true)
        runCurrent()
        telecom.grant = false
        session.setHeld(false)
        runCurrent()
        assertTrue(session.state.value.held)
        assertFalse(media.micEnabled)
    }

    @Test
    fun `mute follows user and telecom and survives hold`() = runTest {
        val session = activeCall()
        session.setMuted(true)
        assertTrue(session.state.value.muted)
        assertFalse(media.micEnabled)

        session.onTelecomHeld(true)
        session.onTelecomHeld(false)
        assertFalse(media.micEnabled)

        session.onTelecomMuted(false)
        assertFalse(session.state.value.muted)
        assertTrue(media.micEnabled)
    }

    @Test
    fun `mute before answering applies to the published track`() = runTest {
        val session = incoming()
        session.setMuted(true)
        session.answer()
        runCurrent()
        assertFalse(media.micEnabled)
    }

    @Test
    fun `dtmf is sent to the backend in order`() = runTest {
        val session = activeCall()
        session.onTelecomHeld(true)
        session.sendDtmf("9")
        session.onTelecomHeld(false)
        session.sendDtmf("1")
        session.sendDtmf("2#x")
        runCurrent()
        assertEquals(listOf("sendDtmf:1", "sendDtmf:2#"), backend.log.takeLast(2))
        assertTrue(session.state.value.dtmfSupported)
    }

    @Test
    fun `digit lost on the way does not end the call`() = runTest {
        val session = activeCall()
        backend.failTimes["sendDtmf"] = 1
        session.sendDtmf("5")
        session.sendDtmf("6")
        runCurrent()
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertEquals("sendDtmf:6", backend.log.last())
    }

    @Test
    fun `dtmf not supported by backend is remembered`() = runTest {
        backend.failures["sendDtmf"] = notSupported()
        val session = activeCall()
        session.sendDtmf("5")
        runCurrent()
        assertFalse(session.state.value.dtmfSupported)
        assertEquals(CallPhase.ACTIVE, session.phase)
        session.sendDtmf("6")
        runCurrent()
        assertEquals(1, backend.count("sendDtmf"))
    }

    @Test
    fun `routes are mirrored and route selection goes to telecom`() = runTest {
        val session = activeCall()
        val speaker = AudioRoute("r-speaker", "Speaker", AudioRouteType.SPEAKER)
        session.onRoutesChanged(listOf(speaker))
        session.onCurrentRouteChanged(speaker)
        assertEquals(listOf(speaker), session.state.value.availableRoutes)
        assertEquals(speaker, session.state.value.currentRoute)
        session.selectRoute("r-speaker")
        runCurrent()
        assertEquals("route:r-speaker", telecom.log.last())
    }

    // ---- Failure handling -----------------------------------------------------------------------

    @Test
    fun `event stream drop recovers by resubscribing`() = runTest {
        val session = activeCall()
        val connectedAt = session.state.value.connectedAt
        backend.breakStream()
        advanceTimeBy(CallSession.EVENT_BACKOFF_MIN_MS + 1)
        assertEquals(2, backend.count("callEvents"))

        // The first event repeats the current state.
        backend.emit(connected)
        advanceTimeBy(CallSession.STREAM_LOSS_LIMIT_MS * 2)
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertEquals(connectedAt, session.state.value.connectedAt)
        assertEquals(listOf("answer"), telecom.log)

        backend.emit(ended(CallEndReason.REMOTE_HANGUP))
        runCurrent()
        assertEquals(CallEndReason.REMOTE_HANGUP, session.endReason)
    }

    @Test
    fun `call that ended during a stream outage is reported by the next stream`() = runTest {
        val session = activeCall()
        backend.breakStream()
        advanceTimeBy(CallSession.EVENT_BACKOFF_MIN_MS + 1)
        backend.emit(ended(CallEndReason.REMOTE_HANGUP))
        runCurrent()
        assertEquals(CallEndReason.REMOTE_HANGUP, session.endReason)
    }

    @Test
    fun `event stream that never recovers fails the call after the limit`() = runTest {
        val session = activeCall()
        backend.streamsBroken = true
        backend.breakStream()
        advanceTimeBy(CallSession.STREAM_LOSS_LIMIT_MS - 1)
        assertEquals(CallPhase.ACTIVE, session.phase)
        advanceTimeBy(2)
        assertEquals(CallPhase.ENDED, session.phase)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(1, backend.count("hangupCall"))
        assertEquals("disconnect:LOCAL", telecom.log.last())
    }

    @Test
    fun `media that stays disconnected fails the call after the limit`() = runTest {
        val session = activeCall()
        media.connected.value = false
        advanceTimeBy(CallSession.MEDIA_LOSS_LIMIT_MS - 1)
        assertEquals(CallPhase.ACTIVE, session.phase)
        advanceTimeBy(2)
        assertEquals(CallEndReason.FAILED, session.endReason)
        assertEquals(1, backend.count("hangupCall"))
        assertTrue(media.closed)
    }

    @Test
    fun `media that never connects fails the call after the limit`() = runTest {
        media.connects = false
        val session = incoming()
        session.answer()
        advanceTimeBy(CallSession.MEDIA_LOSS_LIMIT_MS - 1)
        assertEquals(CallPhase.CONNECTING, session.phase)
        advanceTimeBy(2)
        assertEquals(CallEndReason.FAILED, session.endReason)
    }

    @Test
    fun `network change that webrtc survives keeps the call without a new negotiation`() = runTest {
        val session = activeCall()
        val negotiated = media.log.size
        repeat(3) {
            media.connected.value = false
            advanceTimeBy(CallSession.MEDIA_LOSS_LIMIT_MS - 1)
            media.connected.value = true
            advanceTimeBy(60_000)
        }
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertEquals(negotiated, media.log.size)
    }

    @Test
    fun `offer that comes again gets the same answer without a new negotiation`() = runTest {
        val session = activeCall()
        repeat(2) {
            backend.emit(CallEvent.MediaOffer("o"))
            runCurrent()
        }
        assertEquals(1, media.log.count { it.startsWith("acceptRemoteOffer") })
        assertEquals(
            listOf("answerMedia:answer-to-o", "answerMedia:answer-to-o"),
            backend.log.takeLast(2),
        )
        assertEquals(CallPhase.ACTIVE, session.phase)
    }

    @Test
    fun `media offer that cannot be answered fails the call`() = runTest {
        val session = activeCall()
        media.failRemoteOffer = true
        backend.emit(CallEvent.MediaOffer("o1"))
        runCurrent()
        assertEquals(CallEndReason.FAILED, session.endReason)
    }

    @Test
    fun `telecom hold while connecting is remembered and the call connects held`() = runTest {
        val session = incoming()
        session.answer()
        runCurrent()
        assertEquals(CallPhase.CONNECTING, session.phase)

        session.onTelecomHeld(true)
        assertFalse(media.micEnabled)
        assertFalse(media.remoteEnabled)
        backend.emit(connected)
        runCurrent()

        assertTrue(session.state.value.held)
        assertFalse(media.micEnabled)
        assertFalse(media.remoteEnabled)

        session.onTelecomHeld(false)
        runCurrent()
        assertEquals(CallPhase.ACTIVE, session.phase)
        assertTrue(media.micEnabled)
    }

    @Test
    fun `telecom hold while dialing connects held without asking telecom to activate`() = runTest {
        val session = outgoing()
        runCurrent()
        session.onTelecomHeld(true)
        backend.emit(connected)
        runCurrent()
        assertTrue(session.state.value.held)
        assertFalse(telecom.log.contains("setActive"))
    }

    @Test
    fun `in-app unmute also clears a mute made on a telecom surface`() = runTest {
        val session = activeCall()
        session.onTelecomMuted(true)
        assertTrue(session.state.value.muted)
        assertFalse(media.micEnabled)

        session.setMuted(false)
        runCurrent()
        assertFalse(session.state.value.muted)
        assertTrue(media.micEnabled)
        assertEquals("setMuted:false", telecom.log.last())
    }

    @Test
    fun `answer to a media offer is sent once more after a temporary failure`() = runTest {
        val session = activeCall()
        backend.failTimes["answerMedia"] = 1
        backend.emit(CallEvent.MediaOffer("o"))
        advanceTimeBy(CallSession.RETRY_MS + 1)
        assertEquals(2, backend.count("answerMedia"))
        assertEquals(CallPhase.ACTIVE, session.phase)
    }

    @Test
    fun `telecom attached after the call ended is disconnected with the cause of the end`() = runTest {
        val session = incoming(attach = false)
        runCurrent()
        backend.emit(ended(CallEndReason.CALLER_CANCELLED))
        runCurrent()
        session.attachTelecom(telecom)
        runCurrent()
        assertEquals(listOf("disconnect:MISSED"), telecom.log)
    }

    @Test
    fun `nothing happens after the call ended`() = runTest {
        val session = activeCall()
        session.hangup()
        runCurrent()
        val backendCalls = backend.log.size
        session.answer()
        session.hangup()
        session.hangup()
        session.setHeld(true)
        session.sendDtmf("1")
        session.onTelecomHeld(true)
        session.onTelecomDisconnect()
        session.fail()
        advanceTimeBy(60_000)
        assertEquals(CallEndReason.LOCAL_HANGUP, session.endReason)
        assertEquals(backendCalls, backend.log.size)
    }
}
