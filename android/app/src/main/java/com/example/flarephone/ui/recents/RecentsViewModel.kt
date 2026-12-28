package com.example.flarephone.ui.recents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.flarephone.data.CallLogRepository
import com.example.flarephone.data.CallRecord
import com.example.flarephone.data.ChangeSync
import com.example.flarephone.data.ContactNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class RecentsViewModel(
    callLog: CallLogRepository,
    private val changeSync: ChangeSync,
    contactNames: ContactNames,
) : ViewModel() {
    val calls: StateFlow<List<CallRecord>?> = combine(callLog.calls, contactNames.version) { list, _ ->
        list.map { it.copy(displayName = contactNames.nameFor(it.remoteNumber) ?: it.displayName) }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _syncFailed = MutableStateFlow(false)
    /** True after a failed refresh until [syncErrorShown]. */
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
