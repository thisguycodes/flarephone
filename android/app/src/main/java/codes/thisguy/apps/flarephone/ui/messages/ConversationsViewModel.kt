package codes.thisguy.apps.flarephone.ui.messages

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.ConversationItem
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.ui.common.labels
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** A conversation with its participants' names, or numbers where there is no contact. */
data class ConversationRow(val item: ConversationItem, val title: String)

class ConversationsViewModel(messages: MessageRepository, contactNames: ContactNames) : ViewModel() {
    val conversations: StateFlow<List<ConversationRow>?> = combine(messages.conversations, contactNames.version) { list, _ ->
        list.map { ConversationRow(it, contactNames.labels(it.participants).values.joinToString()) }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
