package codes.thisguy.apps.flarephone.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Names from the phone's contacts. */
interface ContactNames {
    /** Goes up when names may have changed. Combine a list with it to look its names up again. */
    val version: StateFlow<Int>

    /** Null without a match, without READ_CONTACTS, or for an empty number. Cached until [refresh]. */
    suspend fun nameFor(number: String): String?

    fun refresh()
}

class SystemContactNames(context: Context) : ContactNames {
    private val context = context.applicationContext

    /** Empty string: no contact. Replaced by [refresh], so that a lookup under way cannot fill the new one. */
    @Volatile private var cache = ConcurrentHashMap<String, String>()

    private val _version = MutableStateFlow(0)
    override val version: StateFlow<Int> = _version.asStateFlow()

    override suspend fun nameFor(number: String): String? {
        if (number.isBlank()) return null
        val cache = cache
        val name = cache[number] ?: withContext(Dispatchers.IO) { lookUp(number).orEmpty() }.also { cache[number] = it }
        return name.ifBlank { null }
    }

    override fun refresh() {
        cache = ConcurrentHashMap()
        _version.update { it + 1 }
    }

    private fun lookUp(number: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return context.contentResolver.query(uri, arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }
}
