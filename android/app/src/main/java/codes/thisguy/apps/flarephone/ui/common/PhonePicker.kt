package codes.thisguy.apps.flarephone.ui.common

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.PhoneNumberUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Opens the system's contact picker for one phone number. Needs no permission: the picked row is readable. */
@Composable
fun rememberPhonePicker(onPicked: (number: String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val row = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK } ?: return@rememberLauncherForActivityResult
        scope.launch {
            val number = withContext(Dispatchers.IO) {
                context.contentResolver.query(row, arrayOf(Phone.NUMBER), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
            // A contact may hold a number such as 1-800-FLOWERS; the dial pad only takes digits.
            if (number != null) onPicked(PhoneNumberUtils.convertKeypadLettersToDigits(PhoneNumbers.withoutPostDial(number)))
        }
    }
    return {
        try {
            launcher.launch(Intent(Intent.ACTION_PICK).setType(Phone.CONTENT_TYPE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.error_no_contacts_app, Toast.LENGTH_LONG).show()
        }
    }
}
