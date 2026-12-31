package codes.thisguy.apps.flarephone.ui.recents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.ContactNames
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** A call with the contact's name, if there is one. */
data class RecentCall(val record: CallRecord, val name: String?)

class RecentsViewModel(callDao: CallDao, contactNames: ContactNames) : ViewModel() {
    val calls: StateFlow<List<RecentCall>?> = combine(callDao.observeAll(), contactNames.version) { list, _ ->
        list.map { RecentCall(it, contactNames.nameFor(it.remoteNumber)) }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
