package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.PairingCode

/** mock flavor: has always just scanned the code of a new phone, see [FakeBackendApi.newPhone]. */
@Suppress("RedundantSuspendModifier")
object CodeScanner {
    suspend fun scan(activity: Context): String? =
        PairingCode.ADDRESS + PairingCode((activity.appContainer.backend as FakeBackendApi).newPhone.publicKey).digits
}
