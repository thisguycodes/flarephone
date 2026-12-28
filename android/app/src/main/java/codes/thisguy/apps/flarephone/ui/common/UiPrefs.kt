package codes.thisguy.apps.flarephone.ui.common

import android.content.Context

/** Small UI-only flags that do not belong to any repository. */
class UiPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)

    /** Whether the user has been through the setup checklist. */
    var setupSeen: Boolean
        get() = prefs.getBoolean(KEY_SETUP_SEEN, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP_SEEN, value).apply()

    /** Whether the user has been asked for access to the contacts. */
    var contactsAsked: Boolean
        get() = prefs.getBoolean(KEY_CONTACTS_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_CONTACTS_ASKED, value).apply()

    private companion object {
        const val KEY_SETUP_SEEN = "setup_seen"
        const val KEY_CONTACTS_ASKED = "contacts_asked"
    }
}
