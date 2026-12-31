package codes.thisguy.apps.flarephone.backend

import android.content.Context

/** mock flavor: a made-up user, so that signing in needs no Google account and no registration. */
@Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
object GoogleAccount {
    suspend fun idToken(activity: Context): String? = "mock-id-token"

    suspend fun forget(context: Context) = Unit
}
