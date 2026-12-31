package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.PairingCode
import java.util.Base64

/** mock flavor: also plays the new phone, whose code it has always just scanned. Nobody opens the answer. */
object CodeScanner {
    suspend fun scan(activity: Context): String? {
        val publicKey = Base64.getDecoder().decode(SealingKey.generate().publicKey)
        val code = PairingCode(publicKey)
        activity.appContainer.drive.write(null, code.fileName, mac = "", publicKey)
        return PairingCode.ADDRESS + code.digits
    }
}
