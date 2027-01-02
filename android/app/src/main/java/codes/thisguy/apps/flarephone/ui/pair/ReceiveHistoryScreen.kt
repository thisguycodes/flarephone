package codes.thisguy.apps.flarephone.ui.pair

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.view.WindowManager.LayoutParams
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.Received
import codes.thisguy.apps.flarephone.ui.DevTools
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The [code] to scan, or how far the file is ([progress]), or neither while there is no code yet. */
data class ReceiveHistoryState(
    val code: Bitmap? = null,
    val progress: Float? = null,
    val done: Boolean = false,
    @StringRes val error: Int? = null,
)

/**
 * The code stays the same as long as the screen is there, however long the file takes. Going back makes it, and the file,
 * useless.
 */
class ReceiveHistoryViewModel(
    /** Keeps the code when Android ends the process, for example behind the file picker. */
    private val saved: SavedStateHandle,
    /** Null without a connection. */
    private val newCode: suspend () -> PairingCode?,
    private val read: suspend (PairingCode, Uri, progress: (Float) -> Unit) -> Received,
    private val picture: (PairingCode) -> Bitmap,
    private val stopExpecting: () -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(ReceiveHistoryState())
    val state: StateFlow<ReceiveHistoryState> = _state.asStateFlow()

    private val code: PairingCode? get() = saved.get<String>(LINK)?.let(PairingCode::parse)

    init {
        showCode()
    }

    fun showCode() {
        _state.value = ReceiveHistoryState()
        viewModelScope.launch {
            val code = code ?: newCode()?.also { saved[LINK] = PairingCode.ADDRESS + it.digits }
            val picture = code?.let(picture)
            _state.update { it.copy(code = picture, error = if (picture == null) R.string.receive_history_no_connection else null) }
        }
    }

    fun open(file: Uri) {
        val code = code ?: return
        if (_state.value.progress != null) return
        _state.update { it.copy(progress = 0f, error = null) }
        viewModelScope.launch {
            val result = read(code, file) { progress -> _state.update { it.copy(progress = progress) } }
            // No other file is expected for it.
            if (result == Received.ALL) saved[LINK] = null
            _state.update { it.copy(progress = null, done = result == Received.ALL, error = errorFor(result)) }
        }
    }

    override fun onCleared() = stopExpecting()

    private fun errorFor(result: Received) = when (result) {
        Received.ALL -> null
        Received.WRONG_FILE -> R.string.receive_history_wrong_file
        Received.INCOMPLETE -> R.string.receive_history_incomplete
    }

    private companion object {
        const val LINK = "link"
    }
}

/** Android's file picker, where Quick Share has put the file. It is not among the recent files, with which the picker would open. */
private object OpenReceivedFile : ActivityResultContracts.OpenDocument() {
    private val folder =
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:${Environment.DIRECTORY_DOWNLOADS}/Quick Share")

    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI, folder)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveHistoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val viewModel = appViewModel { container ->
        ReceiveHistoryViewModel(
            createSavedStateHandle(),
            newCode = { container.history.newCode()?.also { DevTools.onCode(container, it) } },
            container.history::read,
            picture = { codePicture(context, PairingCode.ADDRESS, it.digits) },
            container::stopExpectingHistory,
        )
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(OpenReceivedFile) { it?.let(viewModel::open) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val size = LocalTextStyle.current.fontSize
                    Text(stringResource(R.string.receive_history), autoSize = TextAutoSize.StepBased(size * 0.5f, size), maxLines = 1)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        // Any type: the other phone's share window or this phone's storage may have changed it.
        ReceiveHistoryContent(state, onChoose = { picker.launch(arrayOf("*/*")) }, viewModel::showCode, onBack, Modifier.padding(padding))
    }
}

@Composable
private fun ReceiveHistoryContent(
    state: ReceiveHistoryState,
    onChoose: () -> Unit,
    onTryAgain: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        // However the phone is held, the whole code fits on the screen.
        val space = minOf(constraints.maxWidth, constraints.maxHeight)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            state.error?.let {
                Text(
                    stringResource(it), Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (state.done) {
                Text(stringResource(R.string.receive_history_done), Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
                Button(onClick = onLeave) { Text(stringResource(R.string.action_done)) }
                return@Column
            }
            if (state.progress != null) {
                HistoryProgress(R.string.receive_history_adding, state.progress)
                return@Column
            }
            if (state.code != null) {
                Text(stringResource(R.string.receive_history_point), Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium)
                Code(state.code, space)
                Text(stringResource(R.string.receive_history_then), Modifier.fillMaxWidth())
                Button(onClick = onChoose) { Text(stringResource(R.string.receive_history_choose)) }
            } else if (state.error != null) {
                Button(onClick = onTryAgain) { Text(stringResource(R.string.action_try_again)) }
            } else {
                CircularProgressIndicator()
            }
            TextButton(onClick = onLeave) { Text(stringResource(R.string.action_not_now)) }
            if (state.code != null) {
                Text(stringResource(R.string.receive_history_note), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Code(code: Bitmap, space: Int) {
    val window = checkNotNull(LocalActivity.current).window
    DisposableEffect(window) {
        // A screenshot could end up in the cloud.
        window.addFlags(LayoutParams.FLAG_SECURE or LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = LayoutParams.BRIGHTNESS_OVERRIDE_FULL }
        onDispose {
            window.clearFlags(LayoutParams.FLAG_SECURE or LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply { screenBrightness = LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        }
    }
    // A whole number of pixels per module, or some would be wider than others.
    val side = space / code.width * code.width
    Image(
        code.asImageBitmap(),
        contentDescription = stringResource(R.string.receive_history_code),
        modifier = Modifier.size(with(LocalDensity.current) { side.toDp() }).clip(MaterialTheme.shapes.medium),
        filterQuality = FilterQuality.None,
    )
}
