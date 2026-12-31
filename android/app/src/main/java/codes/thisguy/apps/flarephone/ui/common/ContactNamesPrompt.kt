package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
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
    var refusedOnce by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Android wants a rationale after the first refusal only. None before and after: it no longer asks.
        if (!granted && !refusedOnce && !activity.wantsRationale()) {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        }
    }
    if (allowed) return
    AssistChip(
        onClick = {
            refusedOnce = activity.wantsRationale()
            request.launch(Manifest.permission.READ_CONTACTS)
        },
        label = { Text(stringResource(R.string.contacts_prompt)) },
        leadingIcon = {
            Icon(painterResource(R.drawable.ic_contacts), contentDescription = null, Modifier.size(AssistChipDefaults.IconSize))
        },
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

private fun Activity.wantsRationale() = shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)
