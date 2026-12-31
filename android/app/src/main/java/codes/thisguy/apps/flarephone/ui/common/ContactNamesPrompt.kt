package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import codes.thisguy.apps.flarephone.R

/** Offers to show contact names instead of numbers, until the user has allowed or refused it. */
@Composable
fun ContactNamesPrompt() {
    val activity = checkNotNull(LocalActivity.current)
    var open by remember { mutableStateOf(activity.canOfferContactNames()) }
    // MainActivity looks the names up again when it resumes after the prompt.
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        open = activity.canOfferContactNames()
    }
    if (!open) return
    ListItem(
        headlineContent = { Text(stringResource(R.string.contacts_prompt)) },
        trailingContent = {
            TextButton(onClick = { request.launch(Manifest.permission.READ_CONTACTS) }) {
                Text(stringResource(R.string.contacts_prompt_allow))
            }
        },
    )
}

/** Android asks for a rationale from the first refusal on, so this needs no memory of its own. */
private fun Activity.canOfferContactNames(): Boolean =
    checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED &&
        !shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)
