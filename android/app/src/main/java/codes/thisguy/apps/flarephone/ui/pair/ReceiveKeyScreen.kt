package codes.thisguy.apps.flarephone.ui.pair

import android.graphics.Bitmap
import android.view.WindowManager.LayoutParams
import androidx.activity.compose.LocalActivity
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.KeyTransfer.Received
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The [code] to scan, or how it ended, or neither while there is no code yet. */
data class ReceiveKeyState(val code: Bitmap? = null, val result: Received? = null)

/** Lives on while the phone is turned. Going back makes the code useless; otherwise it ends by itself. */
class ReceiveKeyViewModel(
    private val receive: suspend (visible: Flow<Boolean>, show: (PairingCode) -> Unit) -> Received,
    private val picture: (PairingCode) -> Bitmap,
    private val onDriveNotAllowed: () -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(ReceiveKeyState())
    val state: StateFlow<ReceiveKeyState> = _state.asStateFlow()
    val visible = MutableStateFlow(false)
    private var work: Job? = null

    init {
        showNewCode()
    }

    fun showNewCode() {
        work?.cancel()
        _state.value = ReceiveKeyState()
        work = viewModelScope.launch {
            val result = receive(visible) { _state.value = ReceiveKeyState(code = picture(it)) }
            if (result == Received.NOT_ALLOWED) onDriveNotAllowed()
            _state.value = ReceiveKeyState(result = result)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveKeyScreen(onBack: () -> Unit, onPasskey: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val viewModel = appViewModel {
        ReceiveKeyViewModel(it.keyTransfer::receive, { code -> codePicture(context, PairingCode.ADDRESS, code.digits) }, it::checkBackup)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LifecycleStartEffect(viewModel) {
        viewModel.visible.value = true
        onStopOrDispose { viewModel.visible.value = false }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val size = LocalTextStyle.current.fontSize
                    Text(stringResource(R.string.receive_key), autoSize = TextAutoSize.StepBased(size * 0.5f, size), maxLines = 1)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        ReceiveKeyContent(state, viewModel::showNewCode, onBack, onPasskey, Modifier.padding(padding))
    }
}

@Composable
internal fun ReceiveKeyContent(
    state: ReceiveKeyState, onNewCode: () -> Unit, onDone: () -> Unit, onPasskey: () -> Unit, modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        // However the phone is held, the whole code fits on the screen.
        val space = minOf(constraints.maxWidth, constraints.maxHeight)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (state.result != null) {
                Text(stringResource(textFor(state.result)), Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
                Button(onClick = if (state.result == Received.DONE) onDone else onNewCode) { Text(stringResource(buttonFor(state.result))) }
            } else {
                Text(stringResource(R.string.receive_key_how), Modifier.fillMaxWidth())
                if (state.code == null) CircularProgressIndicator() else Code(state.code, space)
            }
            if (state.result != Received.DONE) TextButton(onPasskey) { Text(stringResource(R.string.receive_key_passkey)) }
        }
    }
}

@Composable
private fun Code(code: Bitmap, space: Int) {
    val window = checkNotNull(LocalActivity.current).window
    DisposableEffect(window) {
        // A screenshot could end up in Google Photos, beside the Drive that has the other half.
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
        contentDescription = stringResource(R.string.receive_key_code),
        modifier = Modifier.size(with(LocalDensity.current) { side.toDp() }).clip(MaterialTheme.shapes.medium),
        filterQuality = FilterQuality.None,
    )
    Text(stringResource(R.string.receive_key_valid), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall)
}

private fun textFor(result: Received) = when (result) {
    Received.DONE -> R.string.receive_key_done
    Received.EXPIRED -> R.string.receive_key_expired
    Received.WRONG_REPLY -> R.string.receive_key_wrong_reply
    Received.NOT_SAVED -> R.string.receive_key_not_saved
    Received.NO_CONNECTION -> R.string.key_no_connection
    Received.NOT_ALLOWED -> R.string.key_no_drive
}

private fun buttonFor(result: Received) = when (result) {
    Received.DONE -> R.string.action_done
    Received.NO_CONNECTION, Received.NOT_ALLOWED -> R.string.action_try_again
    else -> R.string.receive_key_new_code
}
