package codes.thisguy.apps.flarephone.backend

import android.content.Context
import androidx.core.content.edit

/** [TokenStore] persisted in private SharedPreferences. */
class PrefsTokenStore(context: Context) : TokenStore {
    private val prefs = context.getSharedPreferences("backend_token", Context.MODE_PRIVATE)

    override var token: String?
        get() = prefs.getString(KEY_TOKEN, null)
        set(value) = prefs.edit { putString(KEY_TOKEN, value) }

    private companion object {
        const val KEY_TOKEN = "token"
    }
}
