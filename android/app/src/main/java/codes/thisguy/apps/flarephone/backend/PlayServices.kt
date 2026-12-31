package codes.thisguy.apps.flarephone.backend

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Google Play could not give an answer about this phone and this copy of the app. */
class IntegrityUnavailableException(cause: Throwable) : IOException(cause)

/** The result of a [Task] of Google Play services. A failure of any kind is an [IOException] with its cause. */
suspend fun <T> Task<T>.result(): T = try {
    runInterruptible(Dispatchers.IO) { Tasks.await(this) }
} catch (e: ExecutionException) {
    throw IOException(e.cause)
}
