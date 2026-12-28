package com.example.flarephone.ui

import com.example.flarephone.AppContainer
import com.example.flarephone.backend.IncomingCallSimulator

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
