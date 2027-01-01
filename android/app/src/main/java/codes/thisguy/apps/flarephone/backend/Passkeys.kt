package codes.thisguy.apps.flarephone.backend

import android.content.Context
import java.io.IOException

/**
 * Passkeys of the user for flarephone.app. Each yields a secret of its own, the same on every phone that has
 * it. Both functions show Android's own screens over the activity and throw [PasskeyException].
 */
interface Passkeys {
    /** A new one, never in place of another. Returns its id, in base64url. */
    suspend fun create(activity: Context, userName: String): String

    /** Asks for one of the passkeys with these [ids]. */
    suspend fun secret(activity: Context, ids: List<String>): PasskeySecret
}

/** Never log it. */
class PasskeySecret(val id: String, val secret: ByteArray)

/** [message] is Android's own reason, also when the user closed its screen, or null if the passkey yields no secret. */
class PasskeyException(override val message: String?) : IOException()
