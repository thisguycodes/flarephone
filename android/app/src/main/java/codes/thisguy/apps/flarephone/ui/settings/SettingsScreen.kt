package codes.thisguy.apps.flarephone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.BuildConfig
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.ui.DevTools
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import codes.thisguy.apps.flarephone.ui.setup.openSteps

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onNotice: (Int) -> Unit, onOpenSetup: () -> Unit) {
    val context = LocalContext.current
    val viewModel = appViewModel { SettingsViewModel(it.session) }
    val session by viewModel.session.collectAsStateWithLifecycle()
    val call by context.appContainer.callManager.call.collectAsStateWithLifecycle(null)
    val calling by context.appContainer.callingSetup.status.collectAsStateWithLifecycle()
    var confirmLogout by rememberSaveable { mutableStateOf(false) }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_settings)) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            val loggedIn = session as? SessionState.LoggedIn
            SectionHeader(R.string.settings_account)
            ListItem(
                headlineContent = { Text(loggedIn?.account?.displayName.orEmpty()) },
                supportingContent = { Text(loggedIn?.account?.userId.orEmpty()) },
            )

            SectionHeader(R.string.settings_lines)
            val lines = loggedIn?.account?.lines.orEmpty()
            if (lines.isEmpty()) {
                ListItem(headlineContent = { Text(stringResource(R.string.settings_no_lines)) })
            }
            Column(Modifier.selectableGroup()) {
                lines.forEach { line ->
                    val selected = line.id == loggedIn?.line?.id
                    ListItem(
                        leadingContent = { RadioButton(selected = selected, onClick = null) },
                        headlineContent = { Text("${line.label} · ${PhoneNumbers.format(line.number)}") },
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { viewModel.selectLine(line.id) },
                    )
                }
            }
            if (lines.size > 1) {
                Text(
                    stringResource(R.string.settings_default_line_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            SectionHeader(R.string.settings_calls)
            val ready = calling.ready && lines.isNotEmpty()
            ListItem(
                leadingContent = {
                    Icon(
                        painterResource(if (ready) R.drawable.ic_check_circle else R.drawable.ic_warning),
                        contentDescription = null,
                        tint = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                },
                headlineContent = { Text(stringResource(R.string.setup_title)) },
                supportingContent = {
                    Text(
                        when {
                            lines.isEmpty() -> stringResource(R.string.error_no_line)
                            ready -> stringResource(R.string.settings_calls_ready)
                            else -> stringResource(
                                R.string.settings_calls_missing,
                                calling.openSteps().map { stringResource(it.title) }.joinToString(),
                            )
                        },
                    )
                },
                modifier = Modifier.clickable(role = Role.Button, onClick = onOpenSetup),
            )

            if (DevTools.available) {
                SectionHeader(R.string.settings_developer)
                OutlinedButton(
                    onClick = {
                        if (!DevTools.simulateIncomingCall(context.appContainer)) onNotice(R.string.error_generic)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_simulate_call))
                }
            }

            HorizontalDivider(Modifier.padding(top = 16.dp))
            TextButton(
                onClick = { confirmLogout = true },
                enabled = call == null || call?.phase == CallPhase.ENDED,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(stringResource(R.string.settings_logout), color = MaterialTheme.colorScheme.error)
            }
            Text(
                stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.settings_logout)) },
            text = { Text(stringResource(R.string.settings_logout_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    viewModel.logout()
                }) { Text(stringResource(R.string.settings_logout)) }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun SectionHeader(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
    )
}
