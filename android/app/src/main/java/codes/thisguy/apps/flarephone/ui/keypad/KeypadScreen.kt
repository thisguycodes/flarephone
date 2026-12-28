package codes.thisguy.apps.flarephone.ui.keypad

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.ui.LineUse
import codes.thisguy.apps.flarephone.ui.common.rememberPhonePicker
import codes.thisguy.apps.flarephone.ui.lineFor
import codes.thisguy.apps.flarephone.ui.theme.CallColors

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KeypadScreen(viewModel: KeypadViewModel, onCall: (String) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val pickNumber = rememberPhonePicker { viewModel.dispatch(DialPadAction.Replace(it)) }

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        (session as? SessionState.LoggedIn)?.let { loggedIn ->
            val voiceLines = loggedIn.account.lines.filter { it.capabilities.voice }
            if (voiceLines.size > 1) {
                LinePicker(voiceLines, loggedIn.selectedLineId, viewModel::selectLine)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val pasteLabel = stringResource(R.string.keypad_paste)
            val description = if (state.digits.isEmpty()) stringResource(R.string.keypad_number_empty) else state.digits
            Text(
                text = PhoneNumbers.format(state.digits, session.lineFor(LineUse.VOICE)?.countryIso.orEmpty()),
                style = if (state.digits.length > 14) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.displaySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        onClickLabel = null,
                        onLongClickLabel = pasteLabel,
                        onLongClick = {
                            clipboard.getText()?.text?.let { viewModel.dispatch(DialPadAction.Replace(it)) }
                        },
                        onClick = {},
                    )
                    .semantics { contentDescription = description },
            )
        }
        DialPad(
            onKey = { viewModel.dispatch(DialPadAction.Key(it)) },
            onLongPressZero = { viewModel.dispatch(DialPadAction.LongPressZero) },
        )
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            IconButton(onClick = pickNumber, modifier = Modifier.align(Alignment.CenterStart).padding(start = 24.dp).size(56.dp)) {
                Icon(painterResource(R.drawable.ic_contacts), contentDescription = stringResource(R.string.action_pick_contact))
            }
            FilledIconButton(
                onClick = { onCall(state.digits) },
                enabled = state.canCall,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = CallColors.Answer,
                    contentColor = CallColors.OnAction,
                ),
                modifier = Modifier.size(72.dp),
            ) {
                Icon(painterResource(R.drawable.ic_call), contentDescription = stringResource(R.string.action_call), modifier = Modifier.size(32.dp))
            }
            if (state.digits.isNotEmpty()) {
                val backspace = stringResource(R.string.keypad_backspace)
                val clearAll = stringResource(R.string.keypad_clear)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 24.dp)
                        .size(56.dp)
                        .clip(CircleShape)
                        .combinedClickable(
                            role = Role.Button,
                            onLongClickLabel = clearAll,
                            onLongClick = { viewModel.dispatch(DialPadAction.Clear) },
                            onClick = { viewModel.dispatch(DialPadAction.Backspace) },
                        )
                        .semantics { contentDescription = backspace },
                ) {
                    Icon(painterResource(R.drawable.ic_backspace), contentDescription = null)
                }
            }
        }
    }
}

@Composable
private fun LinePicker(lines: List<Line>, selectedLineId: String?, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selected = lines.firstOrNull { it.id == selectedLineId } ?: lines.first()
    Box {
        AssistChip(
            onClick = { expanded = true },
            label = { Text(stringResource(R.string.keypad_calling_from, selected.label, PhoneNumbers.format(selected.number))) },
            trailingIcon = { Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = null) },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            lines.forEach { line ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(line.label)
                            Text(
                                PhoneNumbers.format(line.number),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(line.id)
                    },
                )
            }
        }
    }
}
