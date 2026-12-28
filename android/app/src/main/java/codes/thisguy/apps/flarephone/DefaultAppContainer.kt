package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.Context
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendModule
import codes.thisguy.apps.flarephone.backend.PrefsTokenStore
import codes.thisguy.apps.flarephone.backend.PushSource
import codes.thisguy.apps.flarephone.backend.TokenStore
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.DefaultCallLogRepository
import codes.thisguy.apps.flarephone.data.DefaultChangeSync
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.SystemContactNames
import codes.thisguy.apps.flarephone.media.MediaEngineFactory
import codes.thisguy.apps.flarephone.media.WebRtcMediaEngineFactory
import codes.thisguy.apps.flarephone.messaging.DefaultMessageRepository
import codes.thisguy.apps.flarephone.push.DefaultAppNotifications
import codes.thisguy.apps.flarephone.push.FcmRegistrationWorker
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.push.PushRegistrar
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import codes.thisguy.apps.flarephone.telecom.DefaultCallManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Builds the object graph in dependency order; every constructor used here is a fixed contract. */
class DefaultAppContainer(app: Application) : AppContainer {
    override val appContext: Context = app
    override val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val tokenStore: TokenStore = PrefsTokenStore(app)
    override val backend: BackendApi = BackendModule.create(app, tokenStore)
    private val db: AppDatabase = AppDatabase.create(app)
    private val requestSync: () -> Unit = { SyncWorker.enqueue(app) }
    override val notifications: AppNotifications = DefaultAppNotifications(app)
    override val contactNames: ContactNames = SystemContactNames(app)
    override val mediaEngineFactory: MediaEngineFactory = WebRtcMediaEngineFactory(app)
    override val session: SessionRepository =
        DefaultSessionRepository(app, backend, tokenStore, appScope, ::endCall)
    override val callLog: CallLogRepository = DefaultCallLogRepository(db)
    override val messages: MessageRepository =
        DefaultMessageRepository(app, db, backend, session, notifications, appScope, requestSync)
    override val changeSync: ChangeSync = DefaultChangeSync(db, backend, session, notifications, contactNames)
    override val callingSetup: CallingSetup = CallingSetup(app, session)
    override val callManager: CallManager =
        DefaultCallManager(app, appScope, backend, mediaEngineFactory, callLog, callingSetup, notifications)
    val pushHandler = PushHandler(session, callManager, callLog, contactNames, requestSync)

    init {
        (backend as? PushSource)?.let { source ->
            // UNDISPATCHED: subscribed before the mock's receiver can script a call in a cold process.
            appScope.launch(start = CoroutineStart.UNDISPATCHED) { source.pushes.collect(pushHandler::handle) }
        }
        appScope.launch {
            var registered = false
            session.state.map { it is SessionState.LoggedIn }.distinctUntilChanged().collect { loggedIn ->
                if (loggedIn) {
                    FcmRegistrationWorker.enqueue(app)
                    requestSync()
                } else {
                    // Whatever is still posted belongs to the user who left.
                    notifications.cancelAll()
                    if (registered) PushRegistrar.unregister(app)
                }
                registered = loggedIn
            }
        }
    }

    /**
     * For [session], which is created before the call manager and may end a stale session right
     * away on another thread. The container is built on the main thread, so this waits for that.
     */
    private suspend fun endCall() = withContext(Dispatchers.Main.immediate) { callManager.endCall() }
}
