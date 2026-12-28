package codes.thisguy.apps.flarephone.push

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

/** Background work for the signed-in user: needs the network, repeats with backoff, ends at sign-out. */
object UserWork {
    /** Sign-out cancels all work with this tag. */
    const val TAG = "user"

    inline fun <reified W : ListenableWorker> request(): OneTimeWorkRequest.Builder =
        OneTimeWorkRequestBuilder<W>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .addTag(TAG)
}
