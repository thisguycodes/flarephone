package codes.thisguy.apps.flarephone.ui.common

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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class SignOutStep { CONFIRM, SIGNING_OUT }

/** A call that comes in while the question is open stops it. */
class SignOutViewModel(private val signOut: suspend () -> Unit, private val inCall: () -> Boolean) : ViewModel() {
    private val _step = MutableStateFlow<SignOutStep?>(null)
    val step: StateFlow<SignOutStep?> = _step.asStateFlow()

    fun ask() {
        _step.value = SignOutStep.CONFIRM
    }

    fun cancel() {
        _step.value = null
    }

    fun confirm() {
        if (inCall()) return cancel()
        _step.value = SignOutStep.SIGNING_OUT
        viewModelScope.launch { signOut() }
    }
}

@Composable
fun signOutViewModel() = appViewModel { SignOutViewModel(it.session::logout, inCall = { it.callManager.active != null }) }

/** The dialog of [viewModel], if it has one. [enabled] is false during a call. */
@Composable
fun SignOutDialog(viewModel: SignOutViewModel, enabled: Boolean) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val asking = (step ?: return) == SignOutStep.CONFIRM
    AlertDialog(
        onDismissRequest = { if (asking) viewModel.cancel() },
        title = { Text(stringResource(R.string.settings_logout)) },
        text = {
            if (asking) {
                Text(stringResource(R.string.settings_logout_confirm))
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.sign_out_erasing))
                }
            }
        },
        confirmButton = { if (asking) TextButton(viewModel::confirm, enabled = enabled) { Text(stringResource(R.string.settings_logout)) } },
        dismissButton = { if (asking) TextButton(viewModel::cancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}
