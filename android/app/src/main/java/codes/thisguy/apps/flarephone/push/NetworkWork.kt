package codes.thisguy.apps.flarephone.push

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

internal val NEEDS_NETWORK = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

/** Background work that needs the network and repeats with backoff. */
internal inline fun <reified W : ListenableWorker> networkWork(): OneTimeWorkRequest.Builder =
    OneTimeWorkRequestBuilder<W>()
        .setConstraints(NEEDS_NETWORK)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
