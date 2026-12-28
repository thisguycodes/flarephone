package codes.thisguy.apps.flarephone.ui.messages

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.ConversationItem
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.ui.common.labels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A conversation with its participants' names, or numbers where there is no contact. */
data class ConversationRow(val item: ConversationItem, val title: String)

class ConversationsViewModel(
    messages: MessageRepository,
    private val changeSync: ChangeSync,
    contactNames: ContactNames,
) : ViewModel() {
    val conversations: StateFlow<List<ConversationRow>?> = combine(messages.conversations, contactNames.version) { list, _ ->
        list.map { ConversationRow(it, contactNames.labels(it.participants).values.joinToString()) }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _syncFailed = MutableStateFlow(false)
    val syncFailed: StateFlow<Boolean> = _syncFailed.asStateFlow()

    fun refresh() {
        if (_refreshing.value) return
        _refreshing.value = true
        viewModelScope.launch {
            try {
                changeSync.sync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _syncFailed.value = true
            } finally {
                _refreshing.value = false
            }
        }
    }

    fun syncErrorShown() {
        _syncFailed.value = false
    }
}
