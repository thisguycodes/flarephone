package codes.thisguy.apps.flarephone.ui.messages

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.Conversation
import codes.thisguy.apps.flarephone.data.MessageRecord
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
    val messages: StateFlow<List<MessageRecord>?> = repository.messages(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The files that are still to be fetched: the id of the message and their position. */
    val missingFiles: StateFlow<Set<Pair<String, Int>>> = repository.missingFiles
        .map { files -> files.map { it.messageId to it.position }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val conversation = Conversation.parse(conversationId)

    /** Name or formatted number of each participant. */
    val names: StateFlow<Map<String, String>> = contactNames.version
        .map { contactNames.labels(conversation.participants) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Why nothing can be sent here, or null if it can. */
    @get:StringRes
    val obstacle: StateFlow<Int?> = session.state
        .map { state ->
            val account = state as? SessionState.LoggedIn
            when {
                account?.signInAgain == true -> R.string.sign_in_again
                // The account has lost the line of this conversation.
                account?.lines.orEmpty().none { it.id == conversation.lineId } -> R.string.thread_no_line
                else -> null
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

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
        if (state.attachments.size >= MAX_ATTACHMENTS || state.attachments.any { it.uri == attachment.uri }) {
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
