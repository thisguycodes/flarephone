package codes.thisguy.apps.flarephone

import android.app.Application
import codes.thisguy.apps.flarephone.telecom.registerPhoneAccount
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory

class PhoneApplication : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.notifications.ensureChannels()
        registerPhoneAccount(this)
    }

    /** Pictures come from the backend, which wants the device token, or from files on this device. */
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { container.httpClient })) }
        .build()
}
