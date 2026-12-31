package codes.thisguy.apps.flarephone.ui

import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.backend.FakeBackendApi

/** Developer affordances of the mock flavor (no server). */
object DevTools {
    const val available: Boolean = true

    fun simulateIncomingCall(container: AppContainer) {
        (container.backend as FakeBackendApi).simulateIncomingCall()
    }

    @Composable
    fun More() {
        val context = LocalContext.current
        OutlinedButton(
            onClick = { context.startActivity(Intent(context, ProfileChecks::class.java)) },
            modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
        ) {
            Text("Check Drive, sign-in and passkey")
        }
    }
}
