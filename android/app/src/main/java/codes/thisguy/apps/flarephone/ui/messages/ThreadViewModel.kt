package codes.thisguy.apps.flarephone.ui.messages

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.ConversationItem
import codes.thisguy.apps.flarephone.data.MessageItem
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.ui.common.labels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ComposerState(
    val text: String = "",
    val attachments: List<OutgoingAttachment> = emptyList(),
    val sending: Boolean = false,
    val sendFailed: Boolean = false,
) {
    val canSend: Boolean get() = !sending && (text.isNotBlank() || attachments.isNotEmpty())
}

class ThreadViewModel(
    private val conversationId: String,
    initialDraft: String?,
    private val repository: MessageRepository,
    session: SessionRepository,
    contactNames: ContactNames,
    /** Tells the notifications which thread is on screen, so its messages are not announced. */
    private val setOpenConversation: (String?) -> Unit,
    /**
     * Holds the composer text across process death. The draft passed in the route is restored
     * with the back stack, so without this a recreated ViewModel would offer an already sent
     * draft again.
     */
    private val savedState: SavedStateHandle,
) : ViewModel() {
    val messages: StateFlow<List<MessageItem>?> = repository.messages(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Not taken from repository.conversations: that list leaves out a thread without messages,
    // and a new thread must still show its recipient, call action and attach button.
    private val lookup = repository.conversation(conversationId)
        .map { Lookup(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private class Lookup(val conversation: ConversationItem?)

    val conversation: StateFlow<ConversationItem?> = lookup.map { it?.conversation }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Name or formatted number of each participant. */
    val names: StateFlow<Map<String, String>> = combine(conversation, contactNames.version) { conversation, _ ->
        contactNames.labels(conversation?.participants.orEmpty())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** True once it is known that the conversation does not exist (e.g. a stale notification). */
    val missing: StateFlow<Boolean> = lookup.map { it != null && it.conversation == null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether the conversation's line may send attachments. */
    val attachmentsAllowed: StateFlow<Boolean> = combine(conversation, session.state) { conversation, state ->
        val lines = (state as? SessionState.LoggedIn)?.account?.lines.orEmpty()
        lines.firstOrNull { it.id == conversation?.lineId }?.capabilities?.mms == true
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _composer =
        MutableStateFlow(ComposerState(text = savedState.get<String>(KEY_TEXT) ?: initialDraft.orEmpty()))
    val composer: StateFlow<ComposerState> = _composer.asStateFlow()

    private val visible = MutableStateFlow(false)

    init {
        // Mark read on open and whenever a new inbound message lands while the thread is showing.
        viewModelScope.launch {
            combine(
                visible,
                repository.messages(conversationId).map { list ->
                    list.lastOrNull { it.direction == MessageDirection.INBOUND }?.id
                },
            ) { isVisible, lastInbound -> lastInbound.takeIf { isVisible } }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { guarded { repository.markRead(conversationId) } }
        }
    }

    fun onVisibilityChange(isVisible: Boolean) {
        visible.value = isVisible
        setOpenConversation(if (isVisible) conversationId else null)
    }

    fun onTextChange(text: String) {
        savedState[KEY_TEXT] = text
        _composer.update { it.copy(text = text, sendFailed = false) }
    }

    fun addAttachment(attachment: OutgoingAttachment) = _composer.update { state ->
        if (state.attachments.size >= MAX_ATTACHMENTS || state.attachments.any { it.localPath == attachment.localPath }) {
            state
        } else {
            state.copy(attachments = state.attachments + attachment, sendFailed = false)
        }
    }

    fun removeAttachment(attachment: OutgoingAttachment) =
        _composer.update { it.copy(attachments = it.attachments - attachment) }

    fun send() {
        val draft = _composer.value
        if (!draft.canSend) return
        _composer.update { it.copy(sending = true, sendFailed = false) }
        viewModelScope.launch {
            val ok = guarded {
                repository.send(conversationId, draft.text.trim().takeIf { it.isNotEmpty() }, draft.attachments)
            }
            // Keep the draft if queuing itself failed; delivery failures show on the message bubble.
            // Saved as empty, not removed: "no saved text" would fall back to the route's draft.
            if (ok) savedState[KEY_TEXT] = ""
            _composer.update { if (ok) ComposerState() else it.copy(sending = false, sendFailed = true) }
        }
    }

    fun retry(messageId: String) {
        viewModelScope.launch { guarded { repository.retry(messageId) } }
    }

    suspend fun attachmentPath(mediaId: String): String? = try {
        repository.ensureDownloaded(mediaId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override fun onCleared() {
        if (visible.value) setOpenConversation(null)
    }

    private suspend fun guarded(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    companion object {
        /** Typical carrier MMS limit. */
        const val MAX_ATTACHMENTS = 10
        private const val KEY_TEXT = "composer_text"
    }
}
