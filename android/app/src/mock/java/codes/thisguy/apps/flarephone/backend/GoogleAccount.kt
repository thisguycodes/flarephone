package codes.thisguy.apps.flarephone.backend

import android.content.Context
import java.util.Base64

/** mock flavor: a made-up user, so that signing in needs no Google account and no registration. */
@Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
object GoogleAccount {
    const val ID = "1"

    suspend fun idToken(activity: Context): String? {
        val claims = """{"sub":"$ID","email":"thisguy@example.com","name":"ThisGuy"}"""
        return "unsigned." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray()) + "."
    }

    suspend fun forget(context: Context) = Unit
}
