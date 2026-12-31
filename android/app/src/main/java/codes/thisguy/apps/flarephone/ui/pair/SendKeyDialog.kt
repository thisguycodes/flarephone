package codes.thisguy.apps.flarephone.ui.pair

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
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
import codes.thisguy.apps.flarephone.data.KeyTransfer.Sent
import codes.thisguy.apps.flarephone.data.PairingCode
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface SendKeyStep {
    class Confirm(val code: PairingCode) : SendKeyStep
    data object Sending : SendKeyStep

    /** [retry] is the code to try again with, if that can help. */
    class Ended(@StringRes val text: Int, val retry: PairingCode? = null) : SendKeyStep
}

/** Gives the backup key to the phone whose code was scanned, here or in another app, once the user agrees. */
class SendKeyViewModel(
    /** Null if the user closed the scanner. */
    private val scanner: suspend (activity: Context) -> String?,
    private val sendKey: suspend (PairingCode) -> Sent,
    private val onDriveNotAllowed: () -> Unit,
) : ViewModel() {
    private val _step = MutableStateFlow<SendKeyStep?>(null)
    val step: StateFlow<SendKeyStep?> = _step.asStateFlow()
    private var work: Job? = null

    fun scan(activity: Context) {
        work?.cancel()
        work = viewModelScope.launch {
            try {
                // What the user has just scanned replaces whatever a link has asked meanwhile.
                scanner(activity)?.let { _step.value = stepFor(it) }
            } catch (e: IOException) {
                Log.w("SendKey", "No scanner", e)
                _step.value = SendKeyStep.Ended(R.string.send_key_no_scanner)
            }
        }
    }

    /** Any app can open a [link], and the user cannot tell codes apart: none may take the place of another. */
    fun ask(link: String) {
        val current = _step.value
        if (current == SendKeyStep.Sending) return
        val open = (current as? SendKeyStep.Confirm)?.code ?: (current as? SendKeyStep.Ended)?.retry
        val next = stepFor(link)
        val same = open == null || open.digits == (next as? SendKeyStep.Confirm)?.code?.digits
        _step.value = if (same) next else SendKeyStep.Ended(R.string.send_key_two_codes)
    }

    private fun stepFor(link: String) =
        PairingCode.parse(link)?.let(SendKeyStep::Confirm) ?: SendKeyStep.Ended(R.string.send_key_not_a_code)

    fun send(code: PairingCode) {
        work?.cancel()
        _step.value = SendKeyStep.Sending
        work = viewModelScope.launch {
            val result = sendKey(code)
            if (result == Sent.NOT_ALLOWED) onDriveNotAllowed()
            _step.value = SendKeyStep.Ended(textFor(result), retry = code.takeIf { result == Sent.NO_CONNECTION })
        }
    }

    fun close() {
        work?.cancel()
        _step.value = null
    }

    private fun textFor(result: Sent) = when (result) {
        Sent.DONE -> R.string.send_key_done
        Sent.NOT_VALID -> R.string.send_key_not_valid
        Sent.NO_KEY -> R.string.send_key_no_key
        Sent.NOT_IN_BACKUP -> R.string.send_key_not_in_backup
        Sent.NO_CONNECTION -> R.string.key_no_connection
        Sent.NOT_ALLOWED -> R.string.send_key_no_drive
    }
}

@Composable
fun SendKeyDialog(viewModel: SendKeyViewModel) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val current = step ?: return
    AlertDialog(
        onDismissRequest = { if (current != SendKeyStep.Sending) viewModel.close() },
        title = { Text(stringResource(if (current is SendKeyStep.Confirm) R.string.send_key_confirm else R.string.send_key)) },
        text = {
            when (current) {
                is SendKeyStep.Confirm -> Text(stringResource(R.string.send_key_confirm_text))
                SendKeyStep.Sending -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.send_key_sending))
                }
                is SendKeyStep.Ended -> Text(stringResource(current.text))
            }
        },
        confirmButton = {
            when (current) {
                is SendKeyStep.Confirm -> TextButton({ viewModel.send(current.code) }) { Text(stringResource(R.string.send_key_send)) }
                SendKeyStep.Sending -> Unit
                is SendKeyStep.Ended ->
                    if (current.retry == null) {
                        TextButton(viewModel::close) { Text(stringResource(R.string.action_ok)) }
                    } else {
                        TextButton({ viewModel.send(current.retry) }) { Text(stringResource(R.string.action_try_again)) }
                    }
            }
        },
        dismissButton = {
            if (current !is SendKeyStep.Ended || current.retry != null) TextButton(viewModel::close) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
