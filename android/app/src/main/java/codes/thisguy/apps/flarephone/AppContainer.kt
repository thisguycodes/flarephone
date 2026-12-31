package codes.thisguy.apps.flarephone

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.util.Log
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendModule
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.PrefsTokenStore
import codes.thisguy.apps.flarephone.backend.PushSource
import codes.thisguy.apps.flarephone.backend.backendClient
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.SystemContactNames
import codes.thisguy.apps.flarephone.media.WebRtcMediaEngine
import codes.thisguy.apps.flarephone.push.DefaultAppNotifications
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.push.RegisterDeviceWorker
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.telecom.AndroidCallHost
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** The object graph, in dependency order. Created once in [PhoneApplication]. */
class AppContainer(app: Application) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tokenStore = PrefsTokenStore(app)

    /** Also loads the pictures of messages, see [PhoneApplication.newImageLoader]. */
    val httpClient: OkHttpClient = backendClient(tokenStore, logging = BuildConfig.DEBUG) {
        Log.w("Session", "The backend refused the token: signed out")
        clearAppData(app)
    }
    val backend: BackendApi = BackendModule.create(app, httpClient)
    private val db = AppDatabase.create(app)
    val calls: CallDao = db.callDao()
    val notifications: AppNotifications = DefaultAppNotifications(app)
    val contactNames: ContactNames = SystemContactNames(app)
    val session: SessionRepository = DefaultSessionRepository(
        app, backend, tokenStore, forgetGoogleAccount = { GoogleAccount.forget(app) }, clearAppData = { clearAppData(app) },
    )
    private val requestSync: () -> Unit = { SyncWorker.enqueue(app) }
    val messages = MessageRepository(app, db, backend, notifications, appScope, requestSync)
    val changeSync = ChangeSync(db, backend, session, notifications, contactNames, onComplete = { SyncWorker.scheduleNext(app) })
    val callingSetup = CallingSetup(app, session)
    val callHost = AndroidCallHost(app, callingSetup)

    /** Main thread only. */
    val callManager = CallManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), backend, { WebRtcMediaEngine(app) }, calls,
        notifications, callHost,
    )
    val pushHandler = PushHandler(
        session, tokenStore, calls, contactNames,
        // Returns once the call service has been started: FCM keeps the process awake only that long.
        ring = { push, name -> withContext(Dispatchers.Main.immediate) { callManager.onIncomingCallPush(push, name) } },
        requestSync,
    )

    init {
        (backend as? PushSource)?.let { source ->
            // UNDISPATCHED: subscribed before the mock's receiver can script a call in a cold process.
            appScope.launch(start = CoroutineStart.UNDISPATCHED) { source.pushes.collect(pushHandler::handle) }
        }
        appScope.launch {
            session.state.map { it is SessionState.LoggedIn }.distinctUntilChanged().filter { it }.collect {
                RegisterDeviceWorker.enqueue(app)
                requestSync()
            }
        }
    }
}

/** As in the system settings. Android stops the app and drops its notifications, jobs and permissions too. */
private fun clearAppData(context: Context) {
    context.getSystemService(ActivityManager::class.java).clearApplicationUserData()
}

val Context.appContainer: AppContainer
    get() = (applicationContext as PhoneApplication).container
