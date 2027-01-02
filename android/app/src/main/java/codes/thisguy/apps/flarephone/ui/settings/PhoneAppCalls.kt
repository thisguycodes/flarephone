package codes.thisguy.apps.flarephone.ui.settings

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.ui.common.CALL_PERMISSIONS

/** Whether the phone's own Phone app offers Flarephone for a call, and whether it asks. Android keeps the first, the app the second. */
@Composable
internal fun PhoneAppCalls(always: Boolean, onNotice: (Int) -> Unit) {
    val context = LocalContext.current
    val container = context.appContainer
    // Android looks for the app in the personal profile only, whichever profile the call comes from. Work and
    // private space are others.
    val otherProfile = remember { context.getSystemService(UserManager::class.java).isProfile }
    var offered by remember { mutableStateOf(false) }
    // Android's questions and its settings all end in a resume.
    LifecycleResumeEffect(Unit) {
        offered = container.callingSetup.isOfferedInPhoneApp()
        onPauseOrDispose {}
    }
    val askForRole = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // Also Android's answer, without a question, once the user has told it not to ask again.
        if (result.resultCode != Activity.RESULT_OK) onNotice(R.string.settings_offer_not_chosen)
    }
    // First, because without them no call is offered. Android answers at once if they are given already.
    // An interrupted question has an empty answer.
    val askForPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (CALL_PERMISSIONS.all { granted[it] == true }) {
            askForRole.launch(context.getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_CALL_REDIRECTION))
        } else {
            onNotice(R.string.settings_offer_no_permissions)
        }
    }

    SwitchRow(
        R.string.settings_offer,
        when {
            otherProfile -> R.string.settings_offer_other_profile
            offered -> R.string.settings_offer_turn_off
            else -> R.string.settings_offer_text
        },
        checked = offered,
        enabled = !otherProfile,
    ) { on ->
        // An app cannot give the role back itself.
        if (on) askForPermissions.launch(CALL_PERMISSIONS) else context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    }
    SwitchRow(
        R.string.choice_always, R.string.settings_always_text, checked = always, enabled = offered && !otherProfile,
        onChange = container.session::setAlwaysFlarephone,
    )
    Text(
        stringResource(R.string.settings_phone_app_emergency),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun SwitchRow(title: Int, text: Int, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(stringResource(text)) },
        trailingContent = { Switch(checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(checked, enabled, Role.Switch, onValueChange = onChange).alpha(if (enabled) 1f else 0.38f),
    )
}
