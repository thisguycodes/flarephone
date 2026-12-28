package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.AppContainer

/** No developer affordances against a real backend. */
object DevTools {
    val available: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun simulateIncomingCall(container: AppContainer): Boolean = false
}
