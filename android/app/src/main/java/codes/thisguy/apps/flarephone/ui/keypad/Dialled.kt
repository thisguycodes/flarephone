package codes.thisguy.apps.flarephone.ui.keypad

import codes.thisguy.apps.flarephone.data.PhoneNumbers

internal const val MAX_DIALLED = 32

/** The number on the dial pad with [key] added: digits, `*`, `#`, and `+` in front. Anything else is ignored. */
internal fun String.dial(key: Char): String {
    val accepted = length < MAX_DIALLED && if (key == '+') isEmpty() else key in '0'..'9' || key == '*' || key == '#'
    return if (accepted) this + key else this
}

/** A pasted, picked or linked number as if it had been typed. */
fun dialled(number: String): String = PhoneNumbers.withoutPostDial(number).fold("", String::dial)
