package codes.thisguy.apps.flarephone.ui.common

import android.app.Application
import codes.thisguy.apps.flarephone.data.Backup.Result
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SignOutViewModelTest {
    private val activity: Application = RuntimeEnvironment.getApplication()
    private var result = CompletableDeferred<Result>()
    private var opens = CompletableDeferred(true)
    private var inCall = false
    private var signOuts = 0
    private val viewModel = SignOutViewModel({ result.await() }, { opens.await() }, { signOuts++ }, { inCall })

    @Test
    fun `it backs up before it signs out`() {
        viewModel.ask()
        assertEquals(SignOutStep.CONFIRM, viewModel.step.value)
        viewModel.confirm(activity)
        assertEquals(SignOutStep.BACKING_UP to 0, viewModel.step.value to signOuts)
        result.complete(Result.COMPLETE)
        assertEquals(SignOutStep.SIGNING_OUT to 1, viewModel.step.value to signOuts)
    }

    @Test
    fun `without a complete backup the user decides`() {
        for (reason in listOf(Result.FAILED, Result.OBSTACLE)) {
            result = CompletableDeferred(reason)
            viewModel.confirm(activity)
            assertEquals(SignOutStep.INCOMPLETE to 0, viewModel.step.value to signOuts)
        }
        viewModel.eraseAnyway()
        assertEquals(1, signOuts)
    }

    @Test
    fun `nothing is erased before the passkey has opened the backup`() {
        result.complete(Result.COMPLETE)
        opens = CompletableDeferred()
        viewModel.confirm(activity)
        assertEquals(SignOutStep.BACKING_UP to 0, viewModel.step.value to signOuts)
        opens.complete(false)
        assertEquals(SignOutStep.PASSKEY_FAILED to 0, viewModel.step.value to signOuts)

        opens = CompletableDeferred(true)
        viewModel.confirm(activity)
        assertEquals(SignOutStep.SIGNING_OUT to 1, viewModel.step.value to signOuts)
    }

    @Test
    fun `cancelled, or with a call, nobody is signed out`() {
        viewModel.confirm(activity)
        viewModel.cancel()
        result.complete(Result.COMPLETE)
        assertNull(viewModel.step.value)

        inCall = true
        viewModel.confirm(activity)
        assertNull(viewModel.step.value)
        assertEquals(0, signOuts)
    }
}
