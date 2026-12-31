package codes.thisguy.apps.flarephone.ui.call

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.telecom.AudioRoute
import codes.thisguy.apps.flarephone.telecom.AudioRouteType
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.common.Formatters
import codes.thisguy.apps.flarephone.ui.common.callerName
import codes.thisguy.apps.flarephone.ui.keypad.DialPad
import kotlinx.coroutines.delay

class CallActions(
    val onAnswer: () -> Unit,
    /** Also declines a ringing call. */
    val onHangup: () -> Unit,
    val onMute: (Boolean) -> Unit,
    val onHold: (Boolean) -> Unit,
    val onSelectRoute: (String) -> Unit,
    val onDtmf: (String) -> Unit,
)

/**
 * What the audio button does: with at most speaker plus one other route it toggles between
 * them; with more (e.g. Bluetooth connected) it opens the picker. Returns the route id to switch
 * to, or null when the picker is needed.
 */
fun quickRouteToggle(current: AudioRoute?, available: List<AudioRoute>): String? {
    val speaker = available.firstOrNull { it.type == AudioRouteType.SPEAKER } ?: return null
    val others = available.filter { it.type != AudioRouteType.SPEAKER }
    if (others.size != 1) return null
    return if (current?.type == AudioRouteType.SPEAKER) others.single().id else speaker.id
}

/** Screen off against the ear: on the earpiece, from dialling until the call ends or is held. */
fun usesProximitySensor(call: CallUiState?): Boolean =
    call?.currentRoute?.type == AudioRouteType.EARPIECE &&
        !call.held && call.phase in setOf(CallPhase.DIALING, CallPhase.CONNECTING, CallPhase.ACTIVE)

@Composable
fun CallScreen(call: CallUiState, actions: CallActions) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.safeDrawingPadding().padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CallHeader(call)
            Spacer(Modifier.weight(1f))
            val ringingIn = call.phase == CallPhase.RINGING && call.direction == CallDirection.INBOUND
            when {
                ringingIn -> IncomingControls(actions)
                call.phase == CallPhase.ENDED -> Spacer(Modifier.height(72.dp))
                else -> InCallControls(call, actions)
            }
        }
    }
}

@Composable
private fun CallHeader(call: CallUiState) {
    val number = PhoneNumbers.format(call.remoteNumber)
    val name = callerName(call.displayName, call.remoteNumber)
    Spacer(Modifier.height(32.dp))
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(96.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_person), contentDescription = null, modifier = Modifier.size(56.dp))
        }
    }
    Spacer(Modifier.height(24.dp))
    Text(
        name,
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.semantics { heading() },
    )
    if (number.isNotBlank() && number != name) {
        Text(number, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(8.dp))
    Text(
        statusText(call),
        style = MaterialTheme.typography.titleMedium,
        color = if (call.phase == CallPhase.ENDED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        // The ticking timer must not be announced every second.
        modifier = if (call.phase == CallPhase.ACTIVE && !call.held) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun statusText(call: CallUiState): String = when (call.phase) {
    CallPhase.RINGING ->
        stringResource(if (call.direction == CallDirection.INBOUND) R.string.call_incoming else R.string.call_dialing)
    CallPhase.DIALING -> stringResource(R.string.call_dialing)
    CallPhase.CONNECTING -> stringResource(R.string.call_connecting)
    CallPhase.ACTIVE -> {
        val connectedAt = call.connectedAt
        if (call.held) {
            stringResource(R.string.call_on_hold)
        } else if (connectedAt == null) {
            stringResource(R.string.call_active)
        } else {
            val now by produceState(System.currentTimeMillis(), connectedAt) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            Formatters.duration(now - connectedAt)
        }
    }
    CallPhase.ENDED -> stringResource(
        when (call.endReason) {
            CallEndReason.BUSY -> R.string.call_ended_busy
            CallEndReason.DECLINED -> R.string.call_ended_declined
            CallEndReason.TIMEOUT -> R.string.call_ended_no_answer
            CallEndReason.CALLER_CANCELLED -> R.string.call_ended_missed
            CallEndReason.ANSWERED_ELSEWHERE -> R.string.call_ended_elsewhere
            CallEndReason.FAILED -> R.string.call_ended_failed
            else -> R.string.call_ended
        },
    )
}

@Composable
private fun IncomingControls(actions: CallActions) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        RoundAction(R.drawable.ic_call_end, R.string.call_decline, hangUpColors(), actions.onHangup)
        RoundAction(R.drawable.ic_call, R.string.call_answer, IconButtonDefaults.filledIconButtonColors(), actions.onAnswer)
    }
}

@Composable
private fun hangUpColors() = IconButtonDefaults.filledIconButtonColors(
    containerColor = MaterialTheme.colorScheme.error,
    contentColor = MaterialTheme.colorScheme.onError,
)

@Composable
private fun RoundAction(@DrawableRes icon: Int, label: Int, colors: IconButtonColors, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(
            onClick = onClick,
            colors = colors,
            modifier = Modifier.size(72.dp),
        ) {
            Icon(painterResource(icon), contentDescription = stringResource(label), modifier = Modifier.size(32.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InCallControls(call: CallUiState, actions: CallActions) {
    var showKeypad by rememberSaveable { mutableStateOf(false) }
    var showRoutes by rememberSaveable { mutableStateOf(false) }
    var dtmfDigits by rememberSaveable { mutableStateOf("") }
    val established = call.phase == CallPhase.ACTIVE
    val held = call.held
    // Digits are only sent during an active call.
    val keypadEnabled = call.dtmfSupported && established && !held
    val route = call.currentRoute

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        ToggleControl(
            icon = if (call.muted) R.drawable.ic_mic_off else R.drawable.ic_mic,
            label = stringResource(if (call.muted) R.string.call_unmute else R.string.call_mute),
            checked = call.muted,
            onClick = { actions.onMute(!call.muted) },
        )
        ToggleControl(
            icon = R.drawable.ic_dialpad,
            label = stringResource(R.string.call_keypad),
            checked = false,
            enabled = keypadEnabled,
            onClick = { showKeypad = true },
        )
        ToggleControl(
            icon = routeIcon(route?.type),
            label = route?.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.call_audio),
            checked = route?.type == AudioRouteType.SPEAKER,
            enabled = call.availableRoutes.isNotEmpty(),
            onClickLabel = stringResource(R.string.call_audio_change),
            onClick = {
                val target = quickRouteToggle(route, call.availableRoutes)
                if (target != null) actions.onSelectRoute(target) else showRoutes = true
            },
        )
        ToggleControl(
            icon = if (held) R.drawable.ic_play_arrow else R.drawable.ic_pause,
            label = stringResource(if (held) R.string.call_resume else R.string.call_hold),
            checked = held,
            enabled = established,
            onClick = { actions.onHold(!held) },
        )
    }
    Spacer(Modifier.height(40.dp))
    FilledIconButton(
        onClick = actions.onHangup,
        colors = hangUpColors(),
        modifier = Modifier.size(72.dp),
    ) {
        Icon(painterResource(R.drawable.ic_call_end), contentDescription = stringResource(R.string.call_hang_up), modifier = Modifier.size(32.dp))
    }

    if (showKeypad) {
        ModalBottomSheet(onDismissRequest = { showKeypad = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (call.dtmfSupported) dtmfDigits.takeLast(24) else stringResource(R.string.call_keypad_not_supported),
                    style = if (call.dtmfSupported) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    modifier = Modifier.height(40.dp),
                )
                DialPad(
                    enabled = keypadEnabled,
                    onKey = { key ->
                        dtmfDigits += key
                        actions.onDtmf(key.toString())
                    },
                )
            }
        }
    }
    if (showRoutes) {
        ModalBottomSheet(onDismissRequest = { showRoutes = false }) {
            Text(
                stringResource(R.string.call_audio),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
            )
            call.availableRoutes.forEach { option ->
                val selected = option.id == route?.id
                ListItem(
                    leadingContent = { Icon(painterResource(routeIcon(option.type)), contentDescription = null) },
                    headlineContent = { Text(option.name.ifBlank { stringResource(R.string.call_audio) }) },
                    trailingContent = {
                        if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = stringResource(R.string.call_route_selected))
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(role = Role.RadioButton) {
                        showRoutes = false
                        actions.onSelectRoute(option.id)
                    },
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@DrawableRes
private fun routeIcon(type: AudioRouteType?): Int = when (type) {
    AudioRouteType.SPEAKER -> R.drawable.ic_volume_up
    AudioRouteType.BLUETOOTH -> R.drawable.ic_bluetooth
    AudioRouteType.WIRED_HEADSET -> R.drawable.ic_headset
    AudioRouteType.STREAMING -> R.drawable.ic_cast
    AudioRouteType.EARPIECE, AudioRouteType.UNKNOWN, null -> R.drawable.ic_phone_in_talk
}

@Composable
private fun ToggleControl(
    @DrawableRes icon: Int,
    label: String,
    checked: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    onClickLabel: String? = null,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp)) {
        FilledTonalIconToggleButton(
            checked = checked,
            onCheckedChange = { onClick() },
            enabled = enabled,
            modifier = Modifier.size(60.dp),
        ) {
            Icon(painterResource(icon), contentDescription = onClickLabel ?: label)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}
