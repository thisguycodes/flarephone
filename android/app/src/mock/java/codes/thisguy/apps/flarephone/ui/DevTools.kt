package codes.thisguy.apps.flarephone.ui

import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.backend.IncomingCallSimulator

/** Developer affordances of the mock flavor (no server). */
object DevTools {
    val available: Boolean = true

    /** Scripts an inbound call on the fake backend (FakeBackendApi implements the simulator). */
    fun simulateIncomingCall(container: AppContainer): Boolean {
        val simulator = container.backend as? IncomingCallSimulator ?: return false
        simulator.simulateIncomingCall()
        return true
    }
}
