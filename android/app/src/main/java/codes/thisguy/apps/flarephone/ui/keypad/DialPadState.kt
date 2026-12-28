package codes.thisguy.apps.flarephone.ui.keypad

import codes.thisguy.apps.flarephone.data.PhoneNumbers

/** Raw dial pad input: digits, `*`, `#`, and an optional leading `+`. */
data class DialPadState(val digits: String = "") {
    val canCall: Boolean get() = digits.any(Char::isDigit)

    companion object {
        const val MAX_LENGTH = 32
    }
}

sealed interface DialPadAction {
    data class Key(val key: Char) : DialPadAction
    /** Long-press on 0: `+` at the start of the number, otherwise a plain 0. */
    data object LongPressZero : DialPadAction
    data object Backspace : DialPadAction
    data object Clear : DialPadAction
    /** Replaces the input, e.g. from a tel: intent or a paste. */
    data class Replace(val number: String) : DialPadAction
}

fun DialPadState.reduce(action: DialPadAction): DialPadState = when (action) {
    is DialPadAction.Key -> append(action.key)
    DialPadAction.LongPressZero -> append(if (digits.isEmpty()) '+' else '0')
    DialPadAction.Backspace -> copy(digits = digits.dropLast(1))
    DialPadAction.Clear -> DialPadState()
    is DialPadAction.Replace ->
        PhoneNumbers.withoutPostDial(action.number).fold(DialPadState()) { state, c -> state.append(c) }
}

private fun DialPadState.append(key: Char): DialPadState {
    val accepted = when {
        digits.length >= DialPadState.MAX_LENGTH -> false
        key == '+' -> digits.isEmpty()
        else -> key.isAsciiDigit() || key == '*' || key == '#'
    }
    return if (accepted) copy(digits = digits + key) else this
}

private fun Char.isAsciiDigit() = this in '0'..'9'
