package codes.thisguy.apps.flarephone

import android.app.Application

class PhoneApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this)
        container.notifications.ensureChannels()
        container.callManager.register()
    }
}
