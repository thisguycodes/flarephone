package com.example.flarephone

import android.app.Application
import android.content.Context
import com.example.flarephone.backend.BackendApi
import com.example.flarephone.backend.BackendModule
import com.example.flarephone.backend.PrefsTokenStore
import com.example.flarephone.backend.PushSource
import com.example.flarephone.backend.TokenStore
import com.example.flarephone.data.AppDatabase
import com.example.flarephone.data.CallLogRepository
import com.example.flarephone.data.ChangeSync
import com.example.flarephone.data.ContactNames
import com.example.flarephone.data.DefaultCallLogRepository
import com.example.flarephone.data.DefaultChangeSync
import com.example.flarephone.data.DefaultSessionRepository
import com.example.flarephone.data.MessageRepository
import com.example.flarephone.data.SessionRepository
import com.example.flarephone.data.SessionState
import com.example.flarephone.data.SystemContactNames
import com.example.flarephone.media.MediaEngineFactory
import com.example.flarephone.media.WebRtcMediaEngineFactory
import com.example.flarephone.messaging.DefaultMessageRepository
import com.example.flarephone.push.DefaultAppNotifications
import com.example.flarephone.push.FcmRegistrationWorker
import com.example.flarephone.push.PushHandler
import com.example.flarephone.push.PushRegistrar
import com.example.flarephone.push.SyncWorker
import com.example.flarephone.telecom.CallManager
import com.example.flarephone.telecom.CallingSetup
import com.example.flarephone.telecom.DefaultCallManager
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
