package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.backend.FakeBackendApi

/** Developer affordances of the mock flavor (no server). */
object DevTools {
    const val available: Boolean = true

    fun simulateIncomingCall(container: AppContainer) {
        (container.backend as FakeBackendApi).simulateIncomingCall()
    }
}
