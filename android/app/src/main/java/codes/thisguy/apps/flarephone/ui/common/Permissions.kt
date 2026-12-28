package codes.thisguy.apps.flarephone.ui.common

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/**
 * Requests a runtime permission. After repeated refusals Android shows no prompt any more and the
 * permission can only be changed on the app's settings page, which is opened instead. Either way
 * the activity resumes afterwards; re-read the permission there.
 */
@Composable
fun rememberPermissionRequest(): (String) -> Unit {
    val activity = checkNotNull(LocalActivity.current)
    // Android wants a rationale exactly while it still prompts after a refusal. True here means the
    // user has just answered a prompt, so a refusal, even the last one, is left alone.
    var promptExpected by rememberSaveable { mutableStateOf(false) }
    // The multiple form reports an interrupted request as an empty result, not as a refusal.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val refused = result.filterValues { granted -> !granted }.keys
        if (refused.isNotEmpty() && !promptExpected && refused.none(activity::shouldShowRequestPermissionRationale)) {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        }
    }
    return { permission ->
        promptExpected = activity.shouldShowRequestPermissionRationale(permission)
        launcher.launch(arrayOf(permission))
    }
}
