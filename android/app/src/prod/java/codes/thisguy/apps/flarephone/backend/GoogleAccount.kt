package codes.thisguy.apps.flarephone.backend

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.GetCredentialException
import codes.thisguy.apps.flarephone.BuildConfig
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential

/** prod flavor: the Google account the user picks in Android's Credential Manager. */
object GoogleAccount {
    private const val TAG = "GoogleAccount"

    /**
     * Shows the account picker over [activity] and returns an ID token for the backend. Google reports an
     * app it does not know the same way as a closed picker, so its reason is always passed on.
     */
    @SuppressLint("CredentialManagerMisuse") // Wants NoCredentialException handled on its own.
    suspend fun idToken(activity: Context): String {
        val request = GetCredentialRequest(listOf(GetSignInWithGoogleOption.Builder(BuildConfig.GOOGLE_CLIENT_ID).build()))
        return try {
            val credential = CredentialManager.create(activity).getCredential(activity, request).credential
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } catch (e: GetCredentialException) {
            Log.w(TAG, "No ID token", e)
            throw NotSignedInByGoogleException(e.message ?: e.type)
        }
    }

    /** After it, the next sign-in offers every account again. */
    suspend fun forget(context: Context) {
        try {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        } catch (e: ClearCredentialException) {
            Log.w(TAG, "The account was not forgotten", e)
        }
    }
}
