package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.Configuration
import androidx.work.impl.WorkManagerImpl
import java.util.concurrent.Executors

/**
 * Makes a WorkManager that stores and schedules work but never runs it the one of this process.
 * Robolectric does not start WorkManager, and WorkManager.initialize() works only once per process.
 */
internal fun installInertWorkManager(context: Context): WorkManagerImpl = install(context, Configuration.Builder().setExecutor { }.build())

/** As above, but operations on the work finish. */
internal fun runningWorkManager(context: Context): WorkManagerImpl =
    install(context, Configuration.Builder().setTaskExecutor(Executors.newSingleThreadExecutor()).build())

private fun install(context: Context, configuration: Configuration) =
    WorkManagerImpl(context, configuration).also(WorkManagerImpl::setDelegate)
