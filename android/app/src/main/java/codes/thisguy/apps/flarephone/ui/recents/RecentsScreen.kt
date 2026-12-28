package codes.thisguy.apps.flarephone.ui.recents

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.ui.common.ContactNamesPrompt
import codes.thisguy.apps.flarephone.ui.common.Formatters
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import codes.thisguy.apps.flarephone.ui.common.callerName

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentsScreen(
    onCall: (number: String, displayName: String?) -> Unit,
    onMessage: (number: String) -> Unit,
    onNotice: (Int) -> Unit,
) {
    val viewModel = appViewModel { RecentsViewModel(it.callLog, it.changeSync, it.contactNames) }
    val calls by viewModel.calls.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val syncFailed by viewModel.syncFailed.collectAsStateWithLifecycle()

    LaunchedEffect(syncFailed) {
        if (syncFailed) {
            onNotice(R.string.error_sync)
            viewModel.syncErrorShown()
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_recents)) }) }) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            val list = calls
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                // The empty state must still scroll, or pull-to-refresh has nothing to drag.
                list.isEmpty() -> LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.recents_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    item { ContactNamesPrompt() }
                    items(list, key = { it.callId }) { record ->
                        CallRow(record, onCall = { onCall(record.remoteNumber, record.displayName) }, onMessage = { onMessage(record.remoteNumber) })
                    }
                }
            }
        }
    }
}

@Composable
private fun CallRow(record: CallRecord, onCall: () -> Unit, onMessage: () -> Unit) {
    val context = LocalContext.current
    val number = PhoneNumbers.format(record.remoteNumber)
    val title = callerName(record.displayName, record.remoteNumber)
    val kind = stringResource(
        when {
            record.missed -> R.string.recents_missed
            record.direction == CallDirection.INBOUND -> R.string.recents_incoming
            else -> R.string.recents_outgoing
        },
    )
    val time = Formatters.relativeTime(context, record.startedAt)
    val duration = record.answeredAt?.let { answered -> record.endedAt?.let { Formatters.duration(it - answered) } }
    val detail = listOfNotNull(kind, number.takeIf { it.isNotBlank() && it != title }, time, duration).joinToString(" · ")
    val accent = if (record.missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant

    ListItem(
        leadingContent = {
            Icon(
                painterResource(
                    when {
                        record.missed -> R.drawable.ic_call_missed
                        record.direction == CallDirection.INBOUND -> R.drawable.ic_call_received
                        else -> R.drawable.ic_call_made
                    },
                ),
                contentDescription = null,
                tint = accent,
            )
        },
        headlineContent = {
            Text(
                title,
                color = if (record.missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (record.missed) FontWeight.SemiBold else null,
                maxLines = 1,
            )
        },
        supportingContent = { Text(detail, maxLines = 1) },
        trailingContent = {
            IconButton(onClick = onMessage) {
                Icon(painterResource(R.drawable.ic_message), contentDescription = stringResource(R.string.action_message_to, title))
            }
        },
        modifier = Modifier.clickable(onClickLabel = stringResource(R.string.action_call), onClick = onCall).padding(horizontal = 4.dp),
    )
}
