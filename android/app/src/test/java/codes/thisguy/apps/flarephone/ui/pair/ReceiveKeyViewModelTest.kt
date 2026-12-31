package codes.thisguy.apps.flarephone.ui.pair

import android.graphics.Bitmap
import androidx.lifecycle.ViewModelStore
import codes.thisguy.apps.flarephone.data.KeyTransfer.Received
import codes.thisguy.apps.flarephone.data.PairingCode
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiveKeyViewModelTest {
    private val code = PairingCode(ByteArray(1_216))
    private val shows = mutableListOf<(PairingCode) -> Unit>()
    private val answers = mutableListOf<CompletableDeferred<Received>>()
    private var cancelled = 0
    private var driveQuestions = 0
    private val viewModel = ReceiveKeyViewModel(
        { _, show ->
            shows += show
            val answer = CompletableDeferred<Received>().also { answers += it }
            try {
                answer.await()
            } finally {
                if (!answer.isCompleted) cancelled++
            }
        },
        { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) },
        { driveQuestions++ },
    )
    private val state get() = viewModel.state.value

    @Test
    fun `the code goes once it has ended, and a new one can follow`() {
        for (result in Received.entries) {
            assertEquals(ReceiveKeyState(), state)
            shows.last()(code)
            assertNotNull(state.code)
            answers.last().complete(result)
            assertEquals(ReceiveKeyState(result = result), state)
            viewModel.showNewCode()
        }
        assertEquals(Received.entries.size + 1, shows.size)
        assertEquals(1, driveQuestions)
        assertEquals(0, cancelled)
    }

    @Test
    fun `leaving the screen gives the code up`() {
        shows.single()(code)
        ViewModelStore().apply { put("screen", viewModel) }.clear()
        assertTrue(answers.single().isActive)
        assertEquals(1, cancelled)
    }
}
