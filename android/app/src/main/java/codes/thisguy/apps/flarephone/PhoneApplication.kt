package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.Context
import codes.thisguy.apps.flarephone.telecom.registerPhoneAccount

open class PhoneApplication : Application() {
    protected open val encryption: Encryption get() = AndroidEncryption
    lateinit var container: AppContainer
        private set

    /** Runs before every content provider, some of which open files. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (BuildConfig.FLAVOR == "prod") eraseMockData(base)
        finishErasing(base, encryption)
    }

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, encryption)
        container.notifications.ensureChannels()
        registerPhoneAccount(this)
    }
}
