package codes.thisguy.apps.flarephone.ui.pair

import android.app.Application
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.KeyTransfer.Sent
import codes.thisguy.apps.flarephone.data.PairingCode
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SendKeyViewModelTest {
    private val activity: Application = RuntimeEnvironment.getApplication()
    private val code = PairingCode(ByteArray(1_216))
    private val link = PairingCode.ADDRESS + code.digits + "000"
    private val sent = mutableListOf<String>()
    private var scanned: () -> String? = { link }
    private var answer = CompletableDeferred(Sent.DONE)
    private var driveQuestions = 0
    private val viewModel = SendKeyViewModel(
        { scanned() },
        { code ->
            sent += code.fileName
            answer.await()
        },
        { driveQuestions++ },
    )
    private val step get() = viewModel.step.value

    private fun confirm() = viewModel.send((step as SendKeyStep.Confirm).code)

    @Test
    fun `both ways ask first, and nothing is sent without an answer`() {
        for (way in listOf({ viewModel.scan(activity) }, { viewModel.ask(link) })) {
            way()
            assertTrue(step is SendKeyStep.Confirm)
            viewModel.close()
            assertNull(step)
            assertEquals(emptyList<String>(), sent)
        }
        viewModel.scan(activity)
        confirm()
        assertEquals(listOf(code.fileName), sent)
        assertEquals(R.string.send_key_done, (step as SendKeyStep.Ended).text)
    }

    @Test
    fun `something else than a code is refused without a question`() {
        for (other in listOf("https://flarephone.app/pair", "https://flarephone.app/pair#0", "https://example.com", "")) {
            viewModel.ask(other)
            val ended = step as SendKeyStep.Ended
            assertEquals(R.string.send_key_not_a_code, ended.text)
            assertNull(ended.retry)
        }
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun `a closed scanner says nothing, a broken one does`() {
        scanned = { null }
        viewModel.scan(activity)
        assertNull(step)
        scanned = { throw IOException("no module") }
        viewModel.scan(activity)
        assertEquals(R.string.send_key_no_scanner, (step as SendKeyStep.Ended).text)
    }

    @Test
    fun `only what can change is offered again, with the same code`() {
        for (result in Sent.entries) {
            answer = CompletableDeferred(result)
            viewModel.close()
            viewModel.ask(link)
            confirm()
            val retry = (step as SendKeyStep.Ended).retry
            if (result == Sent.NO_CONNECTION) assertNotNull(result.name, retry) else assertNull(result.name, retry)
        }
        assertEquals(1, driveQuestions)

        viewModel.ask(link)
        answer = CompletableDeferred(Sent.NO_CONNECTION)
        confirm()
        answer = CompletableDeferred(Sent.DONE)
        viewModel.send((step as SendKeyStep.Ended).retry!!)
        assertEquals(R.string.send_key_done, (step as SendKeyStep.Ended).text)
        assertEquals(setOf(code.fileName), sent.toSet())
    }

    @Test
    fun `a link never takes the place of another code`() {
        val other = PairingCode.ADDRESS + PairingCode(ByteArray(1)).digits
        for (second in listOf(other, "https://flarephone.app/pair#0")) {
            viewModel.ask(link)
            viewModel.ask(second)
            assertEquals(R.string.send_key_two_codes, (step as SendKeyStep.Ended).text)
            assertNull((step as SendKeyStep.Ended).retry)
            viewModel.close()
        }
        assertEquals(emptyList<String>(), sent)

        // The same one again is no other code.
        viewModel.ask(link)
        viewModel.ask(link)
        answer = CompletableDeferred()
        confirm()
        viewModel.ask(other)
        assertEquals(SendKeyStep.Sending, step)
        answer.complete(Sent.NO_CONNECTION)
        assertEquals(R.string.key_no_connection, (step as SendKeyStep.Ended).text)
        viewModel.ask(other)
        assertEquals(R.string.send_key_two_codes, (step as SendKeyStep.Ended).text)
        assertEquals(listOf(code.fileName), sent)
    }

    @Test
    fun `the scanner wins over a link that came while it was open`() {
        scanned = {
            viewModel.ask(PairingCode.ADDRESS + PairingCode(ByteArray(1)).digits)
            link
        }
        viewModel.scan(activity)
        assertEquals(code.digits, (step as SendKeyStep.Confirm).code.digits)
    }

    @Test
    fun `a cancelled one does not come back`() {
        answer = CompletableDeferred()
        viewModel.ask(link)
        confirm()
        assertEquals(SendKeyStep.Sending, step)
        viewModel.close()
        answer.complete(Sent.DONE)
        assertNull(step)
    }
}
