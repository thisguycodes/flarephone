package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.Configuration
import androidx.work.impl.WorkManagerImpl

/**
 * Makes a WorkManager that stores and schedules work but never runs it the one of this process.
 * Robolectric does not start WorkManager, and WorkManager.initialize() works only once per process.
 */
internal fun installInertWorkManager(context: Context): WorkManagerImpl =
    WorkManagerImpl(context, Configuration.Builder().setExecutor { }.build()).also(WorkManagerImpl::setDelegate)
