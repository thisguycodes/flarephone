package codes.thisguy.apps.flarephone.ui.pair

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CodeScanner
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface SendHistoryStep {
    class Confirm(val code: PairingCode) : SendHistoryStep

    /** [progress] is null until the file is begun. */
    class Preparing(val progress: Float?) : SendHistoryStep

    /** [shared]: Android's share window has been opened. */
    class Ready(val file: File, val shared: Boolean) : SendHistoryStep

    /** [retry] is the code to try again with, if that can help. */
    class Ended(@StringRes val text: Int, val retry: PairingCode? = null) : SendHistoryStep
}

/**
 * Makes the file for the phone whose code was scanned, here or in a camera app, once the user agrees. Only for a phone that
 * is signed in to the same account, whoever has opened the link.
 */
class SendHistoryViewModel(
    /** Keeps the question or the file when Android ends the process, for example behind its share window. */
    private val saved: SavedStateHandle,
    /** Null if the user closed the scanner. */
    private val scanner: suspend (activity: Context) -> String?,
    private val isOwn: (PairingCode) -> Boolean,
    private val confirmOwner: suspend () -> Boolean,
    /** Null if the code is not from a phone of the user. */
    private val write: suspend (PairingCode, progress: (Float) -> Unit) -> File?,
) : ViewModel() {
    private val _step = MutableStateFlow<SendHistoryStep?>(null)
    val step: StateFlow<SendHistoryStep?> = _step.asStateFlow()
    private var work: Job? = null

    /** The user has come from a camera app. */
    val byLink: Boolean get() = saved[BY_LINK] ?: false

    init {
        val file = saved.get<String>(FILE)?.let(::File)?.takeIf { it.isFile }
        if (file != null) _step.value = SendHistoryStep.Ready(file, shared = true) else saved.get<String>(LINK)?.let(::show)
    }

    fun scan(activity: Context) {
        work?.cancel()
        work = viewModelScope.launch {
            try {
                scanner(activity)?.let {
                    saved[BY_LINK] = false
                    show(it)
                }
            } catch (e: IOException) {
                Log.w("SendHistory", "No scanner", e)
                saved[BY_LINK] = false
                _step.value = SendHistoryStep.Ended(R.string.send_history_no_scanner)
            }
        }
    }

    /** The newest [link] counts, but it does not stop what the user has agreed to. */
    fun ask(link: String) {
        if (_step.value is SendHistoryStep.Preparing) return
        work?.cancel()
        saved[BY_LINK] = true
        show(link)
    }

    private fun show(link: String) {
        val code = PairingCode.parse(link)
        saved[LINK] = link
        saved[FILE] = null
        _step.value = when {
            code == null -> SendHistoryStep.Ended(R.string.send_history_not_a_code)
            isOwn(code) -> SendHistoryStep.Ended(R.string.send_history_own)
            else -> SendHistoryStep.Confirm(code)
        }
    }

    fun send(code: PairingCode) {
        work?.cancel()
        work = viewModelScope.launch {
            // Otherwise the question stays.
            if (!confirmOwner()) return@launch
            _step.value = SendHistoryStep.Preparing(null)
            _step.value = try {
                val file = write(code) { progress ->
                    _step.update { if (it is SendHistoryStep.Preparing) SendHistoryStep.Preparing(progress) else it }
                }
                saved[FILE] = file?.path
                file?.let { SendHistoryStep.Ready(it, shared = false) } ?: SendHistoryStep.Ended(R.string.send_history_not_valid)
            } catch (e: IOException) {
                failed(code, e)
            } catch (e: BackendException) {
                failed(code, e)
            }
        }
    }

    private fun failed(code: PairingCode, e: Exception): SendHistoryStep {
        Log.w("SendHistory", "No file", e)
        return SendHistoryStep.Ended(R.string.send_history_failed, retry = code)
    }

    fun shared(file: File) {
        _step.value = SendHistoryStep.Ready(file, shared = true)
    }

    fun close() {
        work?.cancel()
        saved[LINK] = null
        saved[FILE] = null
        _step.value = null
    }

    private companion object {
        const val LINK = "link"
        const val FILE = "file"
        const val BY_LINK = "by_link"
    }
}

@Composable
fun sendHistoryViewModel() = appViewModel {
    SendHistoryViewModel(createSavedStateHandle(), CodeScanner::scan, it.history::isOwn, { confirmOwner(it.app) }, it.history::write)
}

@Composable
fun SendHistoryDialog(viewModel: SendHistoryViewModel) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val current = step ?: return
    val activity = checkNotNull(LocalActivity.current)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (current is SendHistoryStep.Ready && !current.shared) {
        LaunchedEffect(current) {
            lifecycle.withResumed { activity.startActivity(shareWindow(activity, current.file)) }
            viewModel.shared(current.file)
        }
    }
    fun close() {
        // Back to the camera app.
        if (viewModel.byLink && !activity.moveTaskToBack(false)) activity.finish()
        viewModel.close()
    }

    AlertDialog(
        onDismissRequest = { if (current !is SendHistoryStep.Preparing) close() },
        title = { Text(stringResource(if (current is SendHistoryStep.Confirm) R.string.send_history_confirm else R.string.send_history)) },
        text = {
            when (current) {
                is SendHistoryStep.Confirm -> Text(stringResource(R.string.send_history_confirm_text))
                is SendHistoryStep.Preparing -> HistoryProgress(R.string.send_history_preparing, current.progress)
                is SendHistoryStep.Ready -> Text(stringResource(R.string.send_history_ready))
                is SendHistoryStep.Ended -> Text(stringResource(current.text))
            }
        },
        confirmButton = {
            when (current) {
                is SendHistoryStep.Confirm -> TextButton({ viewModel.send(current.code) }) { Text(stringResource(R.string.send_history_send)) }
                is SendHistoryStep.Preparing -> Unit
                is SendHistoryStep.Ready -> TextButton(::close) { Text(stringResource(R.string.action_done)) }
                is SendHistoryStep.Ended ->
                    if (current.retry == null) {
                        TextButton(::close) { Text(stringResource(R.string.action_ok)) }
                    } else {
                        TextButton({ viewModel.send(current.retry) }) { Text(stringResource(R.string.action_try_again)) }
                    }
            }
        },
        dismissButton = {
            if (current is SendHistoryStep.Ready) {
                TextButton({ activity.startActivity(shareWindow(activity, current.file)) }) { Text(stringResource(R.string.send_history_again)) }
            } else if (current !is SendHistoryStep.Ended || current.retry != null) {
                TextButton(::close) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

/** Android's share window, for [file] alone. It shows no title for this action, only the extra text. */
private fun shareWindow(context: Context, file: File): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // What the permission is for.
    send.clipData = ClipData.newRawUri(null, uri)
    return Intent.createChooser(send, null).putExtra(Intent.EXTRA_METADATA_TEXT, context.getString(R.string.send_history_share))
}

/** Also keeps the screen on: with it off, Android may stop the app. */
@Composable
internal fun HistoryProgress(@StringRes text: Int, progress: Float?) {
    Column(Modifier.keepScreenOn(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(text))
        if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
    }
}
