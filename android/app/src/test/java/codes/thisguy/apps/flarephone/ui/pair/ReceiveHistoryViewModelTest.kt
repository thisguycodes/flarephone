package codes.thisguy.apps.flarephone.ui.pair

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.Received
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiveHistoryViewModelTest {
    private val file: Uri = Uri.parse("content://files/1")
    private val saved = SavedStateHandle()
    private var stopped = 0
    private var codes = mutableListOf<PairingCode?>()
    private val read = mutableListOf<String>()
    private var progress: (Float) -> Unit = {}
    private var answer = CompletableDeferred<Received>()

    private fun viewModel() = ReceiveHistoryViewModel(
        saved, { codes.removeFirst() },
        { code, _, show ->
            read += code.digits
            progress = show
            answer.await()
        },
        { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) },
        { stopped++ },
    )

    private fun code() = PairingCode(Base64.getEncoder().encodeToString(ByteArray(1_216)))

    @Test
    fun `without a connection there is no code until the next try`() {
        codes += listOf(null, code())
        val viewModel = viewModel()
        assertEquals(ReceiveHistoryState(error = R.string.receive_history_no_connection), viewModel.state.value)
        viewModel.open(file)
        assertEquals(emptyList<String>(), read)
        viewModel.showCode()
        assertNotNull(viewModel.state.value.code)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun `a file that does not fit leaves the code for the next one`() {
        codes += code()
        val viewModel = viewModel()
        for (result in listOf(Received.WRONG_FILE, Received.INCOMPLETE)) {
            answer = CompletableDeferred()
            viewModel.open(file)
            progress(.5f)
            assertEquals(.5f, viewModel.state.value.progress)
            // One at a time.
            viewModel.open(file)
            answer.complete(result)
            viewModel.state.value.run {
                assertNotNull(code)
                assertNotNull(error)
                assertNull(progress)
                assertFalse(done)
            }
        }
        answer = CompletableDeferred(Received.ALL)
        viewModel.open(file)
        assertTrue(viewModel.state.value.done)
        assertNull(viewModel.state.value.error)
        assertEquals(3, read.size)
        assertEquals(1, read.toSet().size)
    }

    @Test
    fun `the code is still the same after Android has ended the process`() {
        val code = code().also { codes += it }
        viewModel()
        answer = CompletableDeferred(Received.ALL)
        viewModel().open(file)
        assertEquals(listOf(code.digits), read)

        // It is used up now.
        val next = code().also { codes += it }
        viewModel().open(file)
        assertEquals(listOf(code.digits, next.digits), read)
    }

    @Test
    fun `leaving the screen ends the waiting`() {
        codes += code()
        val screen = ViewModelStore().apply { put("screen", viewModel()) }
        assertEquals(0, stopped)
        screen.clear()
        assertEquals(1, stopped)
    }
}
