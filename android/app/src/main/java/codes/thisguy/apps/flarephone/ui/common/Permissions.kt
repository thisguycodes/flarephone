package codes.thisguy.apps.flarephone.ui.common

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/** What calls need. */
val CALL_PERMISSIONS = arrayOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.POST_NOTIFICATIONS,
    // Only to hand emergency numbers over to the phone's own dialer, and calls back to the SIM.
    Manifest.permission.CALL_PHONE,
)

/**
 * Asks for what is not allowed yet, once each time the app is opened, as soon as it is [enabled]. Always to be
 * composed, or it forgets that it has asked. Android leaves out what is allowed, and what the user has refused twice.
 */
@Composable
fun RequestPermissions(enabled: Boolean) {
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(enabled) {
        if (!enabled || asked) return@LaunchedEffect
        asked = true
        launcher.launch(CALL_PERMISSIONS)
    }
}

/** The app's page in the system settings, where a refused permission can be allowed. */
fun appSettings(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
