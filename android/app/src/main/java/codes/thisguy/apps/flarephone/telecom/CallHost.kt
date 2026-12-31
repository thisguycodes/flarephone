package codes.thisguy.apps.flarephone.telecom

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.util.Log
import codes.thisguy.apps.flarephone.AppIntents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** What a call needs from Android. */
interface CallHost {
    /** See [CallingSetup.isReady]; otherwise no call is placed or taken. */
    fun isReady(): Boolean

    /** Starts the foreground call service. False if the system refuses (background start). */
    fun startCallService(): Boolean

    /**
     * Opens the call screen for an answer from another Telecom surface. Android only allows this
     * from the background while Telecom has [CallScreenPermit] bound, so it is called in onAnswer.
     */
    fun showCallScreen()

    /**
     * Suspends until the call screen is resumed, then puts the call service into the microphone
     * foreground state. False if Android refuses.
     */
    suspend fun enterMicrophone(): Boolean
}

/** Main thread only. */
class AndroidCallHost(private val context: Context, private val callingSetup: CallingSetup) : CallHost {
    /** Reported by the call screen; a call only gets the microphone while it is resumed. */
    val callScreenResumed = MutableStateFlow(false)

    /** Set by [CallService] while it runs. */
    internal var service: CallService? = null

    override fun isReady(): Boolean {
        val ready = callingSetup.isReady()
        if (!ready) Log.w(CALL_TAG, "not signed in, or a permission is missing")
        return ready
    }

    override fun startCallService(): Boolean = try {
        context.startForegroundService(Intent(context, CallService::class.java))
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        // E.g. the FCM priority was downgraded.
        Log.w(CALL_TAG, "call service start refused")
        false
    }

    override fun showCallScreen() {
        Log.i(CALL_TAG, "answered from telecom")
        context.startActivity(AppIntents.callScreen(context))
    }

    override suspend fun enterMicrophone(): Boolean {
        callScreenResumed.first { it }
        return service?.enterMicrophone() == true
    }
}
