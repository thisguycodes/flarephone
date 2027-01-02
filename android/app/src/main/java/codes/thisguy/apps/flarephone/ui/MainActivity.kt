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
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.ui.theme.FlarephoneTheme
import kotlinx.coroutines.launch

/** Launcher activity; also the target of tel:/sms: intents, of a contact card, of the link in a pairing code and of notification deep links. */
class MainActivity : ComponentActivity() {
    private var pendingDestination by mutableStateOf<IntentDestination?>(null)

    /**
     * Without the extras of the intent. They would be the first saved state of the view models, and any app can start this
     * activity.
     */
    override val defaultViewModelCreationExtras: CreationExtras
        get() = MutableCreationExtras(super.defaultViewModelCreationExtras).apply { set(DEFAULT_ARGS_KEY, Bundle()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Android would store the picture for the recent apps outside of the app's encryption. Screenshots stay possible.
        setRecentsScreenshotEnabled(false)
        // A recreated activity gets its original intent again; only route it the first time.
        // A destination that was not routed yet (the login was in front) is carried
        // over a configuration change or process death instead.
        pendingDestination = if (savedInstanceState == null) {
            IntentRouter.parse(intent)
        } else {
            BundleCompat.getSerializable(savedInstanceState, KEY_PENDING_DESTINATION, IntentDestination::class.java)
        }
        // Without a saved state, a code that was on the screen is gone. In the task of another app there never was one.
        if (savedInstanceState == null && isTaskRoot) appContainer.stopExpectingHistory()
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { appContainer.settleOnceUnlocked() } }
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
        // The user may come back from allowing access to the contacts or from editing one.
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
