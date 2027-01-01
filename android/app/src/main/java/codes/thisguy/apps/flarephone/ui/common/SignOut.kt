package codes.thisguy.apps.flarephone.ui.common

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.Backup
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class SignOutStep { CONFIRM, BACKING_UP, INCOMPLETE, PASSKEY_FAILED, SIGNING_OUT }

/** Backs up, sees whether the passkey opens the backup, then erases. A call that comes in meanwhile stops it. */
class SignOutViewModel(
    private val backUp: suspend () -> Backup.Result,
    private val passkeyOpens: suspend (activity: Context) -> Boolean,
    private val signOut: suspend () -> Unit,
    private val inCall: () -> Boolean,
) : ViewModel() {
    private val _step = MutableStateFlow<SignOutStep?>(null)
    val step: StateFlow<SignOutStep?> = _step.asStateFlow()
    private var work: Job? = null

    fun ask() {
        _step.value = SignOutStep.CONFIRM
    }

    fun cancel() {
        work?.cancel()
        _step.value = null
    }

    /** Also to try it again. */
    fun confirm(activity: Context) {
        _step.value = SignOutStep.BACKING_UP
        work = viewModelScope.launch {
            when {
                backUp() != Backup.Result.COMPLETE -> _step.value = SignOutStep.INCOMPLETE
                // Erasing takes the only other copy of the key.
                !passkeyOpens(activity) -> _step.value = SignOutStep.PASSKEY_FAILED
                else -> erase()
            }
        }
    }

    fun eraseAnyway() {
        work = viewModelScope.launch { erase() }
    }

    private suspend fun erase() {
        if (inCall()) {
            _step.value = null
            return
        }
        _step.value = SignOutStep.SIGNING_OUT
        signOut()
    }
}

@Composable
fun signOutViewModel() = appViewModel {
    SignOutViewModel(it.backup::run, it.backupPasskey::opens, it.session::logout, inCall = { it.callManager.active != null })
}

/** The dialogs of [viewModel], as far as it has any. [enabled] is false during a call. */
@Composable
fun SignOutDialog(viewModel: SignOutViewModel, enabled: Boolean) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val current = step ?: return
    val activity = checkNotNull(LocalActivity.current)
    val working = current == SignOutStep.BACKING_UP || current == SignOutStep.SIGNING_OUT
    AlertDialog(
        onDismissRequest = { if (!working) viewModel.cancel() },
        title = { Text(stringResource(R.string.settings_logout)) },
        text = {
            when (current) {
                SignOutStep.CONFIRM -> Text(stringResource(R.string.settings_logout_confirm))
                SignOutStep.INCOMPLETE -> Text(stringResource(R.string.sign_out_incomplete))
                SignOutStep.PASSKEY_FAILED -> Text(stringResource(R.string.sign_out_passkey_failed))
                else -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Text(stringResource(if (current == SignOutStep.BACKING_UP) R.string.sign_out_backing_up else R.string.sign_out_erasing))
                }
            }
        },
        confirmButton = {
            when (current) {
                SignOutStep.CONFIRM -> TextButton({ viewModel.confirm(activity) }, enabled = enabled) { Text(stringResource(R.string.settings_logout)) }
                SignOutStep.INCOMPLETE, SignOutStep.PASSKEY_FAILED -> {
                    TextButton(viewModel::eraseAnyway, enabled = enabled) { Text(stringResource(R.string.sign_out_anyway)) }
                    TextButton({ viewModel.confirm(activity) }, enabled = enabled) { Text(stringResource(R.string.action_try_again)) }
                }
                else -> Unit
            }
        },
        dismissButton = {
            if (current != SignOutStep.SIGNING_OUT) TextButton(viewModel::cancel) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
