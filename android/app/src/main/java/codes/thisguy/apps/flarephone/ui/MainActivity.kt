package codes.thisguy.apps.flarephone.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.os.BundleCompat
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme

/** Launcher activity; also the target of tel:/sms: intents and of notification deep links. */
class MainActivity : ComponentActivity() {
    private var pendingDestination by mutableStateOf<IntentDestination?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A recreated activity gets its original intent again; only route it the first time.
        // A destination that was not routed yet (login or setup was in front) is carried
        // over a configuration change or process death instead.
        pendingDestination = if (savedInstanceState == null) {
            IntentRouter.parse(intent)
        } else {
            BundleCompat.getSerializable(savedInstanceState, KEY_PENDING_DESTINATION, IntentDestination::class.java)
        }
        setContent {
            FlarephoneTheme {
                PhoneApp(destination = pendingDestination, onDestinationHandled = { pendingDestination = null })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        SyncWorker.enqueue(this)
    }

    override fun onResume() {
        super.onResume()
        // The user may come back from granting a permission or from editing a contact.
        appContainer.callingSetup.refresh()
        appContainer.contactNames.refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable(KEY_PENDING_DESTINATION, pendingDestination)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        IntentRouter.parse(intent)?.let { pendingDestination = it }
    }

    private companion object {
        const val KEY_PENDING_DESTINATION = "pending_destination"
    }
}
