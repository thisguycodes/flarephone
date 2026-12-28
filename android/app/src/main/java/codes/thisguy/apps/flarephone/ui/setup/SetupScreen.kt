package codes.thisguy.apps.flarephone.ui.setup

import android.Manifest
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import codes.thisguy.apps.flarephone.telecom.SetupStatus
import codes.thisguy.apps.flarephone.ui.common.rememberPermissionRequest

/**
 * Everything calls need from the user. MainActivity refreshes [setup] on every resume, which also
 * covers the return from a permission prompt.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(setup: CallingSetup, onClose: () -> Unit) {
    val status by setup.status.collectAsStateWithLifecycle()
    val request = rememberPermissionRequest()

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.setup_title)) }) },
        bottomBar = {
            val modifier = Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            if (status.ready) {
                Button(onClick = onClose, modifier = modifier) { Text(stringResource(R.string.setup_done)) }
            } else {
                TextButton(onClick = onClose, modifier = modifier) { Text(stringResource(R.string.setup_later)) }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            Text(
                stringResource(R.string.setup_intro),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            StepRow(SetupStep.NOTIFICATIONS, status, R.string.setup_notifications_reason, R.string.setup_notifications_allow) {
                request(Manifest.permission.POST_NOTIFICATIONS)
            }
            StepRow(SetupStep.MICROPHONE, status, R.string.setup_microphone_reason, R.string.setup_microphone_allow) {
                request(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
}

/** The button goes away once the step is done. */
@Composable
private fun StepRow(step: SetupStep, status: SetupStatus, reason: Int, action: Int, onAction: () -> Unit) {
    val done = status.isDone(step)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Icon(
            painterResource(if (done) R.drawable.ic_check_circle else R.drawable.ic_radio_button_unchecked),
            contentDescription = null,
            tint = if (done) colors.primary else colors.onSurfaceVariant,
        )
        Spacer(Modifier.width(16.dp))
        Column {
            Column(Modifier.semantics(mergeDescendants = true) {}) {
                Text(stringResource(step.title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text(
                    stringResource(if (done) R.string.setup_granted else R.string.setup_missing),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (done) colors.primary else colors.onSurface,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (!done) {
                FilledTonalButton(onClick = onAction, modifier = Modifier.padding(top = 4.dp)) { Text(stringResource(action)) }
            }
        }
    }
}
