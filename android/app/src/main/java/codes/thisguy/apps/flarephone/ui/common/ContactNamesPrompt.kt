package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import codes.thisguy.apps.flarephone.R

/** Offers to show contact names instead of numbers. Gone once the user has been asked, whatever the answer. */
@Composable
fun ContactNamesPrompt() {
    val context = LocalContext.current
    val prefs = remember { UiPrefs(context) }
    var open by remember {
        mutableStateOf(!prefs.contactsAsked && !context.hasPermission(Manifest.permission.READ_CONTACTS))
    }
    // MainActivity looks the names up again when it resumes after the prompt.
    val request = rememberPermissionRequest()
    if (!open) return
    ListItem(
        headlineContent = { Text(stringResource(R.string.contacts_prompt)) },
        trailingContent = {
            TextButton(onClick = {
                prefs.contactsAsked = true
                open = false
                request(Manifest.permission.READ_CONTACTS)
            }) { Text(stringResource(R.string.contacts_prompt_allow)) }
        },
    )
}
