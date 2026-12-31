package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import codes.thisguy.apps.flarephone.R

/** Offers to show contact names instead of numbers, for as long as the app may not read the contacts. */
@Composable
fun ContactNamesPrompt() {
    val activity = checkNotNull(LocalActivity.current)
    var allowed by remember { mutableStateOf(true) }
    // Both the permission prompt and the settings page end in a resume. MainActivity looks the names up then, too.
    LifecycleResumeEffect(activity) {
        allowed = activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        onPauseOrDispose {}
    }
    var offerSettings by remember { mutableStateOf(false) }
    LifecycleStartEffect(Unit) {
        onStopOrDispose { offerSettings = false }
    }
    if (allowed) return

    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Android's answer both when it no longer asks and when its prompt was closed without a choice.
        offerSettings = !granted && !activity.shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)
    }
    FlowRow(
        Modifier.padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        AssistChip(
            onClick = { request.launch(Manifest.permission.READ_CONTACTS) },
            label = { Text(stringResource(R.string.contacts_prompt)) },
            leadingIcon = {
                Icon(painterResource(R.drawable.ic_contacts), contentDescription = null, Modifier.size(AssistChipDefaults.IconSize))
            },
        )
        if (offerSettings) {
            TextButton(onClick = { activity.openAppSettings() }) { Text(stringResource(R.string.contacts_prompt_settings)) }
        }
    }
}

private fun Context.openAppSettings() =
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
