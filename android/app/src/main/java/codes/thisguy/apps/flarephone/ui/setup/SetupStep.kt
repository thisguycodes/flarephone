package codes.thisguy.apps.flarephone.ui.setup

import androidx.annotation.StringRes
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.telecom.SetupStatus

/** What the user has to allow for calls to work, in the order the checklist shows it. */
enum class SetupStep(@StringRes val title: Int) {
    NOTIFICATIONS(R.string.setup_notifications_title),
    MICROPHONE(R.string.setup_microphone_title),
}

fun SetupStatus.isDone(step: SetupStep): Boolean = when (step) {
    SetupStep.NOTIFICATIONS -> notifications
    SetupStep.MICROPHONE -> microphone
}

fun SetupStatus.openSteps(): List<SetupStep> = SetupStep.entries.filterNot(::isDone)
