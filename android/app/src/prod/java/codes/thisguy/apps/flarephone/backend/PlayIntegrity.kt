package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.BuildConfig
import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import java.io.IOException

/** prod flavor: Google Play's word for this phone and this copy of the app. The backend asks for it at the sign-in. */
object PlayIntegrity {
    private var provider: Task<StandardIntegrityTokenProvider>? = null

    /** Takes some seconds, so it starts when the login screen opens. */
    @Synchronized
    fun prepare(context: Context) {
        // The client id begins with the number of its Cloud project.
        val project = BuildConfig.GOOGLE_CLIENT_ID.substringBefore('-').toLong()
        provider = IntegrityManagerFactory.createStandard(context.applicationContext)
            .prepareIntegrityToken(PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build())
    }

    /** Throws [IntegrityUnavailableException]. */
    suspend fun token(context: Context, challenge: String): String = try {
        try {
            request(context, challenge)
        } catch (e: IOException) {
            // The login screen was open for too long.
            if ((e.cause as? StandardIntegrityException)?.errorCode != StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID) throw e
            prepare(context)
            request(context, challenge)
        }
    } catch (e: IOException) {
        throw IntegrityUnavailableException(e)
    }

    private suspend fun request(context: Context, challenge: String): String =
        prepared(context).result().request(StandardIntegrityTokenRequest.builder().setRequestHash(challenge).build()).result().token()

    /** Prepares again if that has failed, for example without a network. */
    @Synchronized
    private fun prepared(context: Context): Task<StandardIntegrityTokenProvider> {
        if (provider?.let { it.isComplete && !it.isSuccessful } != false) prepare(context)
        return checkNotNull(provider)
    }
}
