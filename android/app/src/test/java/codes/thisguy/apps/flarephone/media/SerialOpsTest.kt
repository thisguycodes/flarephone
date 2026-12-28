package codes.thisguy.apps.flarephone.media

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SerialOpsTest {
    @Test
    fun `operations run one at a time on the webrtc thread`(): Unit = runBlocking {
        val ops = SerialOps("test")
        val active = AtomicInteger()
        val overlaps = AtomicInteger()
        val results = (1..8).map { i ->
            async {
                ops.run {
                    if (active.incrementAndGet() > 1) overlaps.incrementAndGet()
                    delay(5)
                    active.decrementAndGet()
                    Thread.currentThread().name to i
                }
            }
        }.awaitAll()
        assertEquals(0, overlaps.get())
        assertEquals((1..8).toList(), results.map { it.second })
        assertTrue(results.all { it.first.startsWith("sfu-webrtc") })
        ops.close {}
    }

    @Test
    fun `close fails in-flight and later operations and disposes once after them`(): Unit = runBlocking {
        val ops = SerialOps("test")
        val started = CompletableDeferred<Unit>()
        val stillRunningAtDispose = AtomicInteger(-1)
        val running = AtomicInteger()
        val disposed = CountDownLatch(1)
        val disposeCalls = AtomicInteger()

        val inFlight = async {
            runCatching {
                ops.run {
                    running.incrementAndGet()
                    try {
                        started.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
        }
        started.await()

        val dispose = {
            disposeCalls.incrementAndGet()
            disposed.countDown()
        }
        assertTrue(ops.close { stillRunningAtDispose.set(running.get()); dispose() })
        assertFalse(ops.close(dispose))

        val failure = withTimeout(5_000) { inFlight.await() }.exceptionOrNull()
        assertTrue("was $failure", failure is MediaClosedException)
        assertTrue(disposed.await(5, TimeUnit.SECONDS))
        assertEquals(1, disposeCalls.get())
        assertEquals(0, stillRunningAtDispose.get())

        try {
            ops.run { }
            fail("expected MediaClosedException")
        } catch (expected: MediaClosedException) {
        }

        var posted = false
        ops.post { posted = true }
        drainWebRtcThread()
        assertFalse(posted)
    }

    /** Waits until everything queued on the WebRTC thread so far has run. */
    private fun drainWebRtcThread() {
        val latch = CountDownLatch(1)
        WebRtcRuntime.executor.execute { latch.countDown() }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
    }
}
