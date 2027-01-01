package codes.thisguy.apps.flarephone.ui.login

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.PlayIntegrity
import codes.thisguy.apps.flarephone.ui.common.SignOutDialog
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import codes.thisguy.apps.flarephone.ui.common.signOutViewModel

@Composable
fun loginViewModel() = appViewModel { LoginViewModel(it.session, GoogleAccount::idToken, PlayIntegrity::prepare) }

@Composable
fun LoginScreen(viewModel: LoginViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val signOut = signOutViewModel()
    val activity = checkNotNull(LocalActivity.current)
    val askForDrive = rememberLauncherForActivityResult(StartIntentSenderForResult()) { viewModel.onDriveAnswered() }
    LaunchedEffect(Unit) { viewModel.onOpen(activity) }
    LaunchedEffect(state.driveQuestion) {
        val question = state.driveQuestion ?: return@LaunchedEffect
        viewModel.onDriveAsked()
        askForDrive.launch(IntentSenderRequest.Builder(question.intentSender).build())
    }
    SignOutDialog(signOut, enabled = true)

    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(
                painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                // Icon layers have a margin that launchers crop: 72 of 108 dp are meant to be seen.
                modifier = Modifier.size(96.dp).clip(RoundedCornerShape(24.dp)).scale(1.5f),
            )
            if (state.loading) {
                CircularProgressIndicator(Modifier.size(48.dp))
            } else {
                // Google's own picture of the button, light and dark; its branding rules allow no other look.
                Image(
                    painterResource(R.drawable.google_sign_in),
                    contentDescription = stringResource(R.string.login_google),
                    contentScale = ContentScale.FillHeight,
                    modifier = Modifier.height(48.dp).clip(CircleShape).clickable(role = Role.Button) { viewModel.signIn(activity) },
                )
            }
            state.error?.let {
                Text(
                    stringResource(it, state.detail),
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (state.error == R.string.login_error_other_account) {
                TextButton(signOut::ask) { Text(stringResource(R.string.login_erase)) }
            }
        }
    }
}
