package codes.thisguy.apps.flarephone.backend

import android.content.Context
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** prod flavor: the scanner of Google Play services. The app itself needs no camera permission. */
object CodeScanner {
    /** What the QR code says, or null if the user closed the scanner. */
    suspend fun scan(activity: Context): String? = suspendCancellableCoroutine { continuation ->
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(activity, options).startScan().addOnCompleteListener {
            when {
                it.isCanceled -> continuation.resume(null)
                it.isSuccessful -> continuation.resume(it.result.rawValue)
                // Google's scanner says this when it is closed with Back: https://github.com/googlesamples/mlkit/issues/1082
                (it.exception as? MlKitException)?.errorCode == MlKitException.INTERNAL -> continuation.resume(null)
                else -> continuation.resumeWithException(IOException(it.exception))
            }
        }
    }
}
