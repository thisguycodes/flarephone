package codes.thisguy.apps.flarephone.backend

import android.content.Context
import androidx.core.content.edit

/** [TokenStore] persisted in private SharedPreferences. */
class PrefsTokenStore(context: Context) : TokenStore {
    private val prefs = context.getSharedPreferences("backend_token", Context.MODE_PRIVATE)

    override var login: LoginResponse?
        get() {
            val token = prefs.getString(KEY_TOKEN, null) ?: return null
            return LoginResponse(token, prefs.getString(KEY_PUSH_KEY, null) ?: return null)
        }
        set(value) = prefs.edit {
            putString(KEY_TOKEN, value?.token)
            putString(KEY_PUSH_KEY, value?.pushKey)
        }

    private companion object {
        const val KEY_TOKEN = "token"
        const val KEY_PUSH_KEY = "push_key"
    }
}
