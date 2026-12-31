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
import androidx.compose.ui.platform.LocalContext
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
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.ui.common.rememberPhonePicker

/**
 * [onChange] gets the change to make, not the new number: two quick presses can come before the
 * screen is drawn again, and [number] is then out of date. For the same reason [onCall] passes none.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KeypadScreen(number: String, onChange: ((String) -> String) -> Unit, onCall: () -> Unit) {
    val sessionRepository = LocalContext.current.appContainer.session
    val session by sessionRepository.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val pickNumber = rememberPhonePicker { picked -> onChange { dialled(picked) } }

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val line = (session as? SessionState.LoggedIn)?.line
        val lines = (session as? SessionState.LoggedIn)?.account?.lines.orEmpty()
        if (line != null && lines.size > 1) LinePicker(lines, line, sessionRepository::selectLine)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val pasteLabel = stringResource(R.string.keypad_paste)
            val description = if (number.isEmpty()) stringResource(R.string.keypad_number_empty) else number
            Text(
                text = PhoneNumbers.format(number, line?.countryIso.orEmpty()),
                style = if (number.length > 14) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.displaySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        onClickLabel = null,
                        onLongClickLabel = pasteLabel,
                        onLongClick = {
                            clipboard.getText()?.text?.let { pasted -> onChange { dialled(pasted) } }
                        },
                        onClick = {},
                    )
                    .semantics { contentDescription = description },
            )
        }
        DialPad(
            onKey = { key -> onChange { it.dial(key) } },
            onLongPressZero = { onChange { it.dial(if (it.isEmpty()) '+' else '0') } },
        )
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            IconButton(onClick = pickNumber, modifier = Modifier.align(Alignment.CenterStart).padding(start = 24.dp).size(56.dp)) {
                Icon(painterResource(R.drawable.ic_contacts), contentDescription = stringResource(R.string.action_pick_contact))
            }
            FilledIconButton(
                onClick = onCall,
                enabled = number.any(Char::isDigit),
                modifier = Modifier.size(72.dp),
            ) {
                Icon(painterResource(R.drawable.ic_call), contentDescription = stringResource(R.string.action_call), modifier = Modifier.size(32.dp))
            }
            if (number.isNotEmpty()) {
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
                            onLongClick = { onChange { "" } },
                            onClick = { onChange { it.dropLast(1) } },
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
private fun LinePicker(lines: List<Line>, selected: Line, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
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
