package codes.thisguy.apps.flarephone.ui.messages

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.data.Attachment
import codes.thisguy.apps.flarephone.data.MessageRecord
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.PhoneNumbers
import codes.thisguy.apps.flarephone.data.decrypt
import codes.thisguy.apps.flarephone.data.mediaFile
import codes.thisguy.apps.flarephone.ui.common.Formatters
import coil3.compose.AsyncImage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadScreen(
    conversationId: String,
    draft: String?,
    onBack: () -> Unit,
    onCall: (number: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val container = context.appContainer
    val viewModel: ThreadViewModel = viewModel(
        key = "thread:$conversationId",
        factory = viewModelFactory {
            initializer {
                ThreadViewModel(
                    conversationId = conversationId,
                    initialDraft = draft,
                    repository = container.messages,
                    session = container.session,
                    contactNames = container.contactNames,
                    setOpenConversation = { id -> container.notifications.openConversationId = id },
                    savedState = createSavedStateHandle(),
                )
            }
        },
    )
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val missingFiles by viewModel.missingFiles.collectAsStateWithLifecycle()
    val names by viewModel.names.collectAsStateWithLifecycle()
    val composer by viewModel.composer.collectAsStateWithLifecycle()
    val obstacle by viewModel.obstacle.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    LifecycleResumeEffect(conversationId) {
        viewModel.onVisibilityChange(true)
        onPauseOrDispose { viewModel.onVisibilityChange(false) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { viewModel.addAttachment(describeAttachment(context, uri)) }
    }

    // Newest message is index 0 (reverse layout): follow the conversation as it grows.
    val newestId = messages?.lastOrNull()?.id
    LaunchedEffect(newestId) { if (newestId != null) listState.animateScrollToItem(0) }

    val participants = viewModel.conversation.participants
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(names.values.joinToString(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    participants.singleOrNull()?.let { number ->
                        IconButton(onClick = { onCall(number) }) {
                            Icon(painterResource(R.drawable.ic_call), contentDescription = stringResource(R.string.action_call))
                        }
                    }
                },
            )
        },
        bottomBar = {
            Composer(
                state = composer,
                obstacle = obstacle,
                onTextChange = viewModel::onTextChange,
                onAttach = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onRemoveAttachment = viewModel::removeAttachment,
                onSend = viewModel::send,
            )
        },
    ) { padding ->
        val list = messages
        when {
            list == null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            list.isEmpty() -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.thread_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(list.asReversed(), key = { it.id }) { message ->
                    MessageBubble(
                        message = message,
                        isMissing = { position -> message.id to position in missingFiles },
                        sender = message.from?.takeIf { participants.size > 1 }?.let { names[it] ?: PhoneNumbers.format(it) },
                        onRetry = { viewModel.retry(message.id) },
                    )
                }
            }
        }
    }
}

private suspend fun describeAttachment(context: Context, uri: Uri): OutgoingAttachment = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    OutgoingAttachment(uri, contentType = resolver.getType(uri) ?: "image/jpeg", fileName = name)
}

@Composable
private fun MessageBubble(
    message: MessageRecord,
    /** Whether the file at this position is still to be fetched. */
    isMissing: (position: Int) -> Boolean,
    /** Shown above an inbound message; null where it is clear. */
    sender: String?,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    val outbound = message.direction == MessageDirection.OUTBOUND
    val failed = message.status == MessageStatus.FAILED
    val container = when {
        failed -> MaterialTheme.colorScheme.errorContainer
        outbound -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        failed -> MaterialTheme.colorScheme.onErrorContainer
        outbound -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val retryLabel = stringResource(R.string.thread_retry)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (outbound) Alignment.End else Alignment.Start) {
        Surface(
            color = container,
            contentColor = content,
            shape = RoundedCornerShape(
                topStart = 18.dp, topEnd = 18.dp,
                bottomStart = if (outbound) 18.dp else 4.dp, bottomEnd = if (outbound) 4.dp else 18.dp,
            ),
            modifier = Modifier
                .widthIn(max = 320.dp)
                .then(if (failed) Modifier.clickable(onClickLabel = retryLabel, onClick = onRetry) else Modifier),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (sender != null && !outbound) {
                    Text(sender, style = MaterialTheme.typography.labelMedium)
                }
                message.attachments.forEachIndexed { position, attachment ->
                    AttachmentView(attachment, context.mediaFile(message.id, position), isMissing(position))
                }
                message.text?.takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            val meta = MaterialTheme.colorScheme.onSurfaceVariant
            if (failed) {
                Icon(painterResource(R.drawable.ic_error_outline), contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(14.dp))
                Text(
                    stringResource(if (message.attachments.isEmpty()) R.string.thread_failed else R.string.thread_failed_picture),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(Formatters.relativeTime(context, message.sentAt), style = MaterialTheme.typography.labelSmall, color = meta)
                if (outbound) {
                    val (icon, label) = when (message.status) {
                        MessageStatus.DELIVERED -> R.drawable.ic_done_all to R.string.status_delivered
                        MessageStatus.SENT -> R.drawable.ic_check to R.string.status_sent
                        else -> R.drawable.ic_schedule to R.string.status_sending
                    }
                    Icon(painterResource(icon), contentDescription = stringResource(label), tint = meta, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

@Composable
private fun AttachmentView(attachment: Attachment, file: File, missing: Boolean) {
    val image = attachment.contentType.startsWith("image/", ignoreCase = true)
    val key = attachment.key
    val here = !missing && key != null && file.isFile
    if (image && here) {
        // Only in memory. Empty, which shows the error, if it is damaged.
        val content by produceState<ByteArray?>(null, file) {
            value = withContext(Dispatchers.IO) {
                try {
                    file.decrypt(key).use { it.readBytes() }
                } catch (e: IOException) {
                    ByteArray(0)
                }
            }
        }
        AsyncImage(
            model = content,
            contentDescription = attachment.fileName ?: stringResource(R.string.thread_image),
            placeholder = painterResource(R.drawable.ic_insert_drive_file),
            error = painterResource(R.drawable.ic_error_outline),
            fallback = painterResource(R.drawable.ic_insert_drive_file),
            contentScale = ContentScale.Fit,
            modifier = Modifier.widthIn(max = 280.dp).heightIn(max = 320.dp).clip(RoundedCornerShape(12.dp)),
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_insert_drive_file), contentDescription = null)
            Spacer(Modifier.width(8.dp))
            val label = when {
                image && !missing -> stringResource(R.string.thread_image_gone)
                image -> attachment.fileName ?: stringResource(R.string.thread_image)
                else -> attachment.fileName ?: attachment.contentType
            }
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Composer(
    state: ComposerState,
    obstacle: Int?,
    onTextChange: (String) -> Unit,
    onAttach: () -> Unit,
    onRemoveAttachment: (OutgoingAttachment) -> Unit,
    onSend: () -> Unit,
) {
    Surface(tonalElevation = 2.dp) {
        if (obstacle != null) {
            Text(stringResource(obstacle), Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp))
            return@Surface
        }
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            if (state.sendFailed) {
                Text(
                    stringResource(R.string.thread_queue_failed),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (state.attachments.isNotEmpty()) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.attachments, key = { it.uri }) { attachment ->
                        Box {
                            AsyncImage(
                                model = attachment.uri,
                                contentDescription = attachment.fileName ?: stringResource(R.string.thread_image),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)),
                            )
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(48.dp)
                                    .clickable(
                                        onClickLabel = stringResource(R.string.thread_remove_attachment),
                                        enabled = !state.sending,
                                        onClick = { onRemoveAttachment(attachment) },
                                    ),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.thread_remove_attachment),
                                    tint = MaterialTheme.colorScheme.inverseOnSurface,
                                    modifier = Modifier.size(20.dp).background(MaterialTheme.colorScheme.inverseSurface, CircleShape).padding(2.dp),
                                )
                            }
                        }
                    }
                }
            }
            Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.Bottom) {
                IconButton(
                    onClick = onAttach,
                    enabled = !state.sending && state.attachments.size < ThreadViewModel.MAX_ATTACHMENTS,
                ) {
                    Icon(painterResource(R.drawable.ic_attach_file), contentDescription = stringResource(R.string.thread_attach))
                }
                OutlinedTextField(
                    value = state.text,
                    onValueChange = onTextChange,
                    placeholder = { Text(stringResource(R.string.thread_message_hint)) },
                    enabled = !state.sending,
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                FilledIconButton(onClick = onSend, enabled = state.canSend) {
                    Icon(painterResource(R.drawable.ic_send), contentDescription = stringResource(R.string.thread_send))
                }
            }
        }
    }
}
