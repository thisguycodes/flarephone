package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.data.PairingCode

/** No developer affordances against a real backend. */
object DevTools {
    const val available: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun simulateIncomingCall(container: AppContainer) = Unit

    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun onCode(container: AppContainer, code: PairingCode) = Unit
}
