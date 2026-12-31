package codes.thisguy.apps.flarephone.ui.keypad

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import codes.thisguy.apps.flarephone.R

private data class PadKey(val key: Char, val letters: String)

private val PAD_ROWS = listOf(
    listOf(PadKey('1', ""), PadKey('2', "ABC"), PadKey('3', "DEF")),
    listOf(PadKey('4', "GHI"), PadKey('5', "JKL"), PadKey('6', "MNO")),
    listOf(PadKey('7', "PQRS"), PadKey('8', "TUV"), PadKey('9', "WXYZ")),
    listOf(PadKey('*', ""), PadKey('0', "+"), PadKey('#', "")),
)

/** 4x3 telephone keypad with key tones. [onLongPressZero] is null where `+` makes no sense (in-call DTMF). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialPad(
    onKey: (Char) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongPressZero: (() -> Unit)? = null,
) {
    val tones = rememberKeyTones()
    Column(modifier.widthIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PAD_ROWS.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { pad ->
                    val label = when (pad.key) {
                        '*' -> stringResource(R.string.dialpad_star)
                        '#' -> stringResource(R.string.dialpad_pound)
                        else -> pad.key.toString()
                    }
                    val longPress = onLongPressZero?.takeIf { pad.key == '0' }
                    val plusLabel = stringResource(R.string.dialpad_plus_hint)
                    val presses = remember { MutableInteractionSource() }
                    LaunchedEffect(presses, tones) {
                        presses.interactions.collect {
                            when (it) {
                                is PressInteraction.Press -> tones.start(pad.key)
                                is PressInteraction.Release, is PressInteraction.Cancel -> tones.stop()
                            }
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1.5f)
                            .alpha(if (enabled) 1f else 0.38f)
                            .clip(CircleShape)
                            .combinedClickable(
                                interactionSource = presses,
                                indication = ripple(),
                                enabled = enabled,
                                role = Role.Button,
                                onLongClickLabel = if (longPress != null) plusLabel else null,
                                onLongClick = longPress,
                                onClick = { onKey(pad.key) },
                            )
                            .semantics { contentDescription = label },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clearAndSetSemantics { },
                            ) {
                                Text(pad.key.toString(), style = MaterialTheme.typography.headlineMedium)
                                if (pad.letters.isNotEmpty()) {
                                    Text(
                                        pad.letters,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
