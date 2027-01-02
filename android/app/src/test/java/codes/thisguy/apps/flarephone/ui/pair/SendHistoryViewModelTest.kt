package codes.thisguy.apps.flarephone.ui.pair

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.FakeBackend
import codes.thisguy.apps.flarephone.data.PairingCode
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SendHistoryViewModelTest {
    private val activity: Application = RuntimeEnvironment.getApplication()
    private val own = Base64.getEncoder().encodeToString(ByteArray(1_216))
    private val code = PairingCode(own.replaceFirst('A', 'B'))
    private val link = PairingCode.ADDRESS + code.digits + "000"
    private val file = File.createTempFile("history", null)
    private val saved = SavedStateHandle()
    private val written = mutableListOf<String>()
    private var progress: (Float) -> Unit = {}
    private var scanned: () -> String? = { link }
    private var owner = CompletableDeferred(true)
    private var answer = CompletableDeferred<File?>(file)
    private val viewModel = viewModel()
    private val step get() = viewModel.step.value

    private fun viewModel() = SendHistoryViewModel(
        saved, { scanned() }, { it.isFor(own) }, { owner.await() },
        { code, show ->
            written += code.digits
            progress = show
            answer.await()
        },
    )

    private fun confirm() = viewModel.send((step as SendHistoryStep.Confirm).code)
    private fun text() = (step as SendHistoryStep.Ended).text

    @Test
    fun `both ways ask first, and nothing is written without an answer`() {
        for ((byLink, way) in listOf(false to { viewModel.scan(activity) }, true to { viewModel.ask(link) })) {
            way()
            assertTrue(step is SendHistoryStep.Confirm)
            assertEquals(byLink, viewModel.byLink)
            viewModel.close()
            assertNull(step)
            assertEquals(emptyList<String>(), written)
        }
        viewModel.scan(activity)
        confirm()
        assertEquals(listOf(code.digits), written)
        (step as SendHistoryStep.Ready).run {
            assertEquals(this@SendHistoryViewModelTest.file, file)
            assertFalse(shared)
            viewModel.shared(file)
        }
        assertTrue((step as SendHistoryStep.Ready).shared)
    }

    @Test
    fun `something else than the code of another phone is refused without a question`() {
        for (other in listOf("https://flarephone.app/pair", "https://flarephone.app/pair#0", "https://example.com", "")) {
            viewModel.ask(other)
            assertEquals(R.string.send_history_not_a_code, text())
        }
        viewModel.ask(PairingCode.ADDRESS + PairingCode(own).digits)
        assertEquals(R.string.send_history_own, text())
        assertEquals(emptyList<String>(), written)
    }

    @Test
    fun `a closed scanner says nothing, a broken one does`() {
        scanned = { null }
        viewModel.scan(activity)
        assertNull(step)
        scanned = { throw IOException("no module") }
        viewModel.scan(activity)
        assertEquals(R.string.send_history_no_scanner, text())
    }

    @Test
    fun `without the screen lock the question stays and nothing is written`() {
        owner = CompletableDeferred()
        viewModel.ask(link)
        confirm()
        assertTrue(step is SendHistoryStep.Confirm)
        owner.complete(false)
        assertTrue(step is SendHistoryStep.Confirm)
        assertEquals(emptyList<String>(), written)
    }

    @Test
    fun `only what can change is offered again, with the same code`() {
        answer = CompletableDeferred<File?>().apply { complete(null) }
        viewModel.ask(link)
        confirm()
        assertEquals(R.string.send_history_not_valid, text())
        assertNull((step as SendHistoryStep.Ended).retry)

        for (error in listOf(IOException("no space"), FakeBackend.networkError())) {
            viewModel.ask(link)
            answer = CompletableDeferred<File?>().apply { completeExceptionally(error) }
            confirm()
            assertEquals(R.string.send_history_failed, text())
        }
        answer = CompletableDeferred(file)
        viewModel.send((step as SendHistoryStep.Ended).retry!!)
        assertTrue(step is SendHistoryStep.Ready)
        assertEquals(setOf(code.digits), written.toSet())
    }

    @Test
    fun `the newest link counts, but does not stop what was agreed to`() {
        val other = PairingCode(own.replaceFirst('A', 'C'))
        viewModel.ask(link)
        viewModel.ask(link)
        viewModel.ask(PairingCode.ADDRESS + other.digits)
        assertEquals(other.digits, (step as SendHistoryStep.Confirm).code.digits)
        // Its question for the screen lock is for the one before.
        owner = CompletableDeferred()
        confirm()
        viewModel.ask(link)
        owner.complete(true)
        assertEquals(code.digits, (step as SendHistoryStep.Confirm).code.digits)

        answer = CompletableDeferred()
        confirm()
        progress(.5f)
        viewModel.ask(PairingCode.ADDRESS + other.digits)
        assertEquals(.5f, (step as SendHistoryStep.Preparing).progress)
        answer.complete(file)
        assertTrue(step is SendHistoryStep.Ready)
        assertEquals(listOf(code.digits), written)
    }

    @Test
    fun `a cancelled one does not come back`() {
        answer = CompletableDeferred()
        viewModel.ask(link)
        confirm()
        viewModel.close()
        progress(.5f)
        answer.complete(file)
        assertNull(step)
        assertNull(viewModel().step.value)
    }

    @Test
    fun `after Android has ended the process the question or the file is still there`() {
        viewModel.ask(link)
        assertEquals(code.digits, (viewModel().step.value as SendHistoryStep.Confirm).code.digits)
        assertTrue(viewModel().byLink)
        // While the file was made: asked again.
        answer = CompletableDeferred()
        confirm()
        assertTrue(viewModel().step.value is SendHistoryStep.Confirm)
        answer.complete(file)
        assertTrue((viewModel().step.value as SendHistoryStep.Ready).shared)
        file.delete()
        assertTrue(viewModel().step.value is SendHistoryStep.Confirm)
    }
}
