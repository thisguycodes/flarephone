package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.backend.FakeBackendApi
import codes.thisguy.apps.flarephone.backend.OtherPhone
import codes.thisguy.apps.flarephone.data.PairingCode

/** Developer affordances of the mock flavor (no server). */
object DevTools {
    const val available: Boolean = true

    fun simulateIncomingCall(container: AppContainer) {
        (container.backend as FakeBackendApi).simulateIncomingCall()
    }

    /** Another phone scans it at once. */
    suspend fun onCode(container: AppContainer, code: PairingCode) = OtherPhone.send(container, code)
}
