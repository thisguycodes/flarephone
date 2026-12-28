package codes.thisguy.apps.flarephone.ui.messages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.ConversationItem
import codes.thisguy.apps.flarephone.ui.common.Formatters
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import codes.thisguy.apps.flarephone.ui.common.rememberPhonePicker

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationsScreen(
    onOpen: (conversationId: String) -> Unit,
    onNewMessage: () -> Unit,
    onNotice: (Int) -> Unit,
) {
    val viewModel = appViewModel { ConversationsViewModel(it.messages, it.changeSync, it.contactNames) }
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val syncFailed by viewModel.syncFailed.collectAsStateWithLifecycle()

    LaunchedEffect(syncFailed) {
        if (syncFailed) {
            onNotice(R.string.error_sync)
            viewModel.syncErrorShown()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_messages)) }) },
        floatingActionButton = {
            FloatingActionButton(onClick = onNewMessage) {
                Icon(painterResource(R.drawable.ic_edit), contentDescription = stringResource(R.string.messages_new))
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            val list = conversations
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                list.isEmpty() -> LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.messages_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.item.id }) { row ->
                        ConversationListItem(row.title, row.item, onClick = { onOpen(row.item.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversationListItem(title: String, conversation: ConversationItem, onClick: () -> Unit) {
    val context = LocalContext.current
    val unread = conversation.unreadCount > 0
    ListItem(
        headlineContent = {
            Text(
                title,
                fontWeight = if (unread) FontWeight.Bold else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            Text(
                conversation.snippet,
                fontWeight = if (unread) FontWeight.SemiBold else null,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                Text(Formatters.relativeTime(context, conversation.updatedAt), style = MaterialTheme.typography.labelSmall)
                if (unread) {
                    val description = pluralStringResource(R.plurals.messages_unread, conversation.unreadCount, conversation.unreadCount)
                    Badge(Modifier.semantics { contentDescription = description }) {
                        Text(if (conversation.unreadCount > 99) "99+" else conversation.unreadCount.toString())
                    }
                }
            }
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** Recipient entry for a new thread; several numbers may be separated by commas. */
@Composable
fun NewMessageDialog(onDismiss: () -> Unit, onConfirm: (recipients: List<String>) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val recipients = input.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
    val pickNumber = rememberPhonePicker { number ->
        input = if (recipients.isEmpty()) number else "${recipients.joinToString()}, $number"
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.messages_new)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(stringResource(R.string.messages_recipient)) },
                supportingText = { Text(stringResource(R.string.messages_recipient_hint)) },
                trailingIcon = {
                    IconButton(onClick = pickNumber) {
                        Icon(painterResource(R.drawable.ic_contacts), contentDescription = stringResource(R.string.action_pick_contact))
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(recipients) }, enabled = recipients.isNotEmpty()) {
                Text(stringResource(R.string.action_continue))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
