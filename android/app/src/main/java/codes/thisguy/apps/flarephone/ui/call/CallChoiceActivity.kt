package codes.thisguy.apps.flarephone.ui.call

import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.telecom.CallRedirection
import codes.thisguy.apps.flarephone.ui.common.callerName
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme

/** Asks how to place a call that was dialled in the phone's own Phone app, see [AppIntents.chooseCall]. Going back places none. */
class CallChoiceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val number = checkNotNull(intent.data).schemeSpecificPart
        val dialled = checkNotNull(intent.getParcelableExtra(AppIntents.EXTRA_DIALLED, Uri::class.java))
        val sim = checkNotNull(intent.getParcelableExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle::class.java))
        setContent {
            FlarephoneTheme {
                val name by produceState<String?>(null) { value = appContainer.contactNames.nameFor(number) }
                CallChoice(
                    number, name,
                    onFlarephone = { callWithFlarephone(number) },
                    onSim = {
                        CallRedirection.callWithSim(this, dialled, sim)
                        finish()
                    },
                    onAlways = {
                        appContainer.session.setAlwaysFlarephone(true)
                        callWithFlarephone(number)
                    },
                    onDismiss = ::finish,
                )
            }
        }
    }

    private fun callWithFlarephone(number: String) {
        startActivity(AppIntents.placeCall(this, number))
        finish()
    }
}

@Composable
private fun CallChoice(
    number: String, name: String?, onFlarephone: () -> Unit, onSim: () -> Unit, onAlways: () -> Unit, onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.choice_title, callerName(name, number))) },
        text = name?.let { { Text(PhoneNumbers.format(number)) } },
        confirmButton = {
            Column {
                Button(onFlarephone, Modifier.fillMaxWidth()) { Text(stringResource(R.string.app_name)) }
                OutlinedButton(onSim, Modifier.fillMaxWidth()) { Text(stringResource(R.string.choice_sim)) }
                TextButton(onAlways, Modifier.fillMaxWidth()) { Text(stringResource(R.string.choice_always)) }
            }
        },
    )
}
