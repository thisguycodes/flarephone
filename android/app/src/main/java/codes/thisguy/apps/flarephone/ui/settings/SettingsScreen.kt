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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import codes.thisguy.apps.flarephone.ui.common.SignOutDialog
import codes.thisguy.apps.flarephone.ui.common.signOutViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onReceiveKey: () -> Unit, onSendKey: () -> Unit, onNotice: (Int) -> Unit) {
    val container = LocalContext.current.appContainer
    val session by container.session.state.collectAsStateWithLifecycle()
    val call by container.callManager.call.collectAsStateWithLifecycle(null)
    val canSignOut = call == null || call?.phase == CallPhase.ENDED
    val signOut = signOutViewModel()

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_settings)) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            val loggedIn = session as? SessionState.LoggedIn
            SectionHeader(R.string.settings_account)
            ListItem(
                headlineContent = { Text(loggedIn?.account?.name.orEmpty()) },
                supportingContent = { Text(loggedIn?.account?.email.orEmpty()) },
            )

            SectionHeader(R.string.settings_lines)
            val lines = loggedIn?.lines.orEmpty()
            if (lines.isEmpty()) {
                ListItem(headlineContent = { Text(stringResource(R.string.settings_no_lines)) })
            }
            Column(Modifier.selectableGroup()) {
                lines.forEach { line ->
                    val selected = line.id == loggedIn?.line?.id
                    ListItem(
                        leadingContent = { RadioButton(selected = selected, onClick = null) },
                        headlineContent = { Text("${line.label} · ${PhoneNumbers.format(line.number)}") },
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { container.session.selectLine(line.id) },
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

            SectionHeader(R.string.settings_phone_app)
            PhoneAppCalls(always = loggedIn?.alwaysFlarephone == true, onNotice)

            SectionHeader(R.string.settings_backup)
            ListItem(
                headlineContent = { Text(stringResource(R.string.receive_key)) },
                supportingContent = { Text(stringResource(R.string.settings_receive_key)) },
                modifier = Modifier.clickable(role = Role.Button, onClick = onReceiveKey),
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.send_key)) },
                supportingContent = { Text(stringResource(R.string.settings_send_key)) },
                modifier = Modifier.clickable(role = Role.Button, onClick = onSendKey),
            )

            if (DevTools.available) {
                SectionHeader(R.string.settings_developer)
                OutlinedButton(
                    onClick = { DevTools.simulateIncomingCall(container) },
                    modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_simulate_call))
                }
            }

            HorizontalDivider(Modifier.padding(top = 16.dp))
            TextButton(
                onClick = signOut::ask,
                enabled = canSignOut,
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

    SignOutDialog(signOut, enabled = canSignOut)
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
