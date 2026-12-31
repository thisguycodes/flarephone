package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.BuildConfig
import okhttp3.OkHttpClient

/** prod flavor: the real backend at [BuildConfig.BACKEND_BASE_URL]. */
object BackendModule {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, client: OkHttpClient): BackendApi =
        RetrofitBackendApi.create(BuildConfig.BACKEND_BASE_URL, client)
}
