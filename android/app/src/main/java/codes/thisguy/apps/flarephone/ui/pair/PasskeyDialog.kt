package codes.thisguy.apps.flarephone.ui.pair

import android.content.Context
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.DriveNotAllowedException
import codes.thisguy.apps.flarephone.backend.PasskeyException
import codes.thisguy.apps.flarephone.data.NoOtherBackupException
import codes.thisguy.apps.flarephone.data.PasskeyTask
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface PasskeyStep {
    data object Working : PasskeyStep

    /** What failed is [task]. [detail] is the reason that [text] names. [locked]: without another key, this phone has no backup. */
    data class Failed(val task: PasskeyTask, @StringRes val text: Int, val detail: String, val locked: Boolean) : PasskeyStep
}

/** Creates or uses the passkey for the backup; Android shows the questions. */
class PasskeyViewModel(
    private val protect: suspend (activity: Context, task: PasskeyTask) -> Unit,
    private val locked: () -> Boolean,
) : ViewModel() {
    private val _step = MutableStateFlow<PasskeyStep?>(null)
    val step: StateFlow<PasskeyStep?> = _step.asStateFlow()

    /** [quiet]: the user has not asked for it, so a failure only leaves the bar at the top. */
    fun start(activity: Context, task: PasskeyTask = PasskeyTask.PROTECT, quiet: Boolean = false) {
        if (_step.value == PasskeyStep.Working) return
        _step.value = PasskeyStep.Working
        viewModelScope.launch {
            val failure = try {
                protect(activity, task)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Passkey", "Failed", e)
                textFor(e) to (e as? PasskeyException)?.message.orEmpty()
            }
            _step.value = failure?.takeUnless { quiet }?.let { (text, detail) -> PasskeyStep.Failed(task, text, detail, locked()) }
        }
    }

    fun close() {
        _step.value = null
    }

    private fun textFor(e: Exception) = when {
        e is PasskeyException -> if (e.message == null) R.string.passkey_no_secret else R.string.passkey_failed
        e is NoOtherBackupException -> R.string.passkey_no_other_backup
        e is DriveNotAllowedException -> R.string.key_no_drive
        e is IOException -> R.string.key_no_connection
        e is GeneralSecurityException -> R.string.passkey_wrong
        else -> R.string.error_generic
    }
}

@Composable
fun PasskeyDialog(viewModel: PasskeyViewModel, onReceiveKey: () -> Unit) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val failed = step as? PasskeyStep.Failed ?: return
    val activity = checkNotNull(LocalActivity.current)
    AlertDialog(
        onDismissRequest = viewModel::close,
        title = { Text(stringResource(R.string.passkey)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(failed.text, failed.detail))
                if (failed.locked) {
                    Text(stringResource(R.string.passkey_locked))
                    TextButton({
                        viewModel.close()
                        onReceiveKey()
                    }) { Text(stringResource(R.string.receive_key)) }
                    TextButton({ viewModel.start(activity, PasskeyTask.START_OVER) }) { Text(stringResource(R.string.passkey_start_over)) }
                }
            }
        },
        confirmButton = { TextButton({ viewModel.start(activity, failed.task) }) { Text(stringResource(R.string.action_try_again)) } },
        dismissButton = { TextButton(viewModel::close) { Text(stringResource(R.string.action_cancel)) } },
    )
}
