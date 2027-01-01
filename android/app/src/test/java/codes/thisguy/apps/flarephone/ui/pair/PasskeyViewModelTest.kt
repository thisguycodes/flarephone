package codes.thisguy.apps.flarephone.ui.pair

import android.app.Application
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.PasskeyException
import codes.thisguy.apps.flarephone.data.NoOtherBackupException
import codes.thisguy.apps.flarephone.data.PasskeyTask
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PasskeyViewModelTest {
    private val activity: Application = RuntimeEnvironment.getApplication()
    private val started = mutableListOf<PasskeyTask>()
    private var protect: suspend () -> Unit = {}
    private var locked = false
    private val viewModel = PasskeyViewModel(
        { _, task ->
            started += task
            protect()
        },
        { locked },
    )

    @Test
    fun `it runs once at a time and ends without a word`() {
        val answer = CompletableDeferred<Unit>()
        protect = answer::await
        viewModel.start(activity)
        viewModel.start(activity, PasskeyTask.START_OVER)
        assertEquals(listOf(PasskeyTask.PROTECT), started)
        assertEquals(PasskeyStep.Working, viewModel.step.value)
        answer.complete(Unit)
        assertNull(viewModel.step.value)
    }

    @Test
    fun `a failure has its reason, but not after the sign-in`() {
        for ((failure, expected) in listOf(
            PasskeyException("[16] reason") to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.passkey_failed, "[16] reason", false),
            PasskeyException(null) to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.passkey_no_secret, "", false),
            DriveNotAllowedException() to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.key_no_drive, "", false),
            IOException("no network") to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.key_no_connection, "", false),
            NoOtherBackupException() to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.passkey_no_other_backup, "", false),
            GeneralSecurityException() to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.passkey_wrong, "", false),
            IllegalStateException() to PasskeyStep.Failed(PasskeyTask.PROTECT, R.string.error_generic, "", false),
        )) {
            protect = { throw failure }
            for ((isLocked, task) in listOf(false to PasskeyTask.PROTECT, true to PasskeyTask.START_OVER)) {
                locked = isLocked
                viewModel.start(activity, task)
                // With the task: trying again has to do the same.
                assertEquals(expected.copy(task = task, locked = isLocked), viewModel.step.value)
                viewModel.close()
                viewModel.start(activity, quiet = true)
                assertNull(viewModel.step.value)
            }
        }
    }
}
