package codes.thisguy.apps.flarephone.ui.recents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.telecom.CallUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** A call with the contact's name, if there is one. */
data class RecentCall(val record: CallRecord, val name: String?)

/** [current] is the latest call of this phone. A call whose end is not known shows only while it is that one. */
class RecentsViewModel(callDao: CallDao, current: Flow<CallUiState?>, contactNames: ContactNames) : ViewModel() {
    private val currentId = current.map { it?.callId }.distinctUntilChanged()

    val calls: StateFlow<List<RecentCall>?> = combine(callDao.observeAll(), currentId, contactNames.version) { list, id, _ ->
        list.filter { it.endReason != null || it.callId == id }.map { RecentCall(it, contactNames.nameFor(it.remoteNumber)) }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
