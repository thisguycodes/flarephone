package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendModule
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.PlayIntegrity
import codes.thisguy.apps.flarephone.backend.PushSource
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.backendClient
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.History
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.PhoneDatabase
import codes.thisguy.apps.flarephone.data.PlainData
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.Sync
import codes.thisguy.apps.flarephone.data.SystemContactNames
import codes.thisguy.apps.flarephone.data.Vault
import codes.thisguy.apps.flarephone.media.WebRtcMediaEngine
import codes.thisguy.apps.flarephone.push.DefaultAppNotifications
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.push.RegisterDeviceWorker
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.telecom.AndroidCallHost
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** The object graph, in dependency order. Created once in [PhoneApplication]. */
class AppContainer(val app: Application, encryption: Encryption) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val identity = Identity(
        KeystoreFile(File(app.noBackupFilesDir, "identity"), KeystoreKey.PUSH, encryption), plain = File(app.noBackupFilesDir, "identity.json"),
    )
    val phone = PhoneDatabase.open(app, encryption)
    private val plain = PlainData(app, phone, identity).also { runBlocking { it.takeState() } }

    /** The messages and the history of calls, while the phone is unlocked. */
    val vault = Vault(app, encryption, identity, plain, appScope) {
        queue.settle()
        requestSync()
    }
    val backend: BackendApi =
        BackendModule.create(app, backendClient(identity, logging = BuildConfig.DEBUG) { tokens.tokenAfter(it) })
    private val tokens: TokenRenewal = TokenRenewal(identity, backend)
    val notifications: AppNotifications = DefaultAppNotifications(app)
    val contactNames: ContactNames = SystemContactNames(app)
    val session: SessionRepository = DefaultSessionRepository(
        phone, vault, backend, identity, appScope, integrityToken = { PlayIntegrity.token(app, it) },
        forgetGoogleAccount = { GoogleAccount.forget(app) }, eraseAppData = { eraseAppData(app, encryption) },
    )
    private val requestSync: () -> Unit = { SyncWorker.enqueue(app) }
    private val upToDate: () -> Unit = { SyncWorker.scheduleNext(app) }
    val messages = MessageRepository(app, vault, phone, notifications, appScope, requestSync)
    private val queue: QueueStore = QueueStore(app, phone, vault, identity, notifications, contactNames)
    val sync = Sync(app, phone, vault, backend, identity, tokens, queue, upToDate)
    val history = History(app, phone, vault, backend, identity, sync, queue, requestSync)
    val callingSetup = CallingSetup(app, session)
    val callHost = AndroidCallHost(app, callingSetup)

    /** Main thread only. */
    val callManager = CallManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), backend, { WebRtcMediaEngine(app) }, queue::add,
        callHost,
    )
    val pushHandler = PushHandler(
        session, identity, phone, queue, contactNames,
        // Returns once the call service has been started: FCM keeps the process awake only that long.
        ring = { call, name -> withContext(Dispatchers.Main.immediate) { callManager.onIncomingCall(call, name) } },
        upToDate, requestSync,
    )

    /** To be called when the phone may have been unlocked. Android tells nobody of it reliably. */
    fun settle(): Job = appScope.launch { queue.settle() }

    /** For as long as the app is on the screen. The screen can be there before Android's Keystore knows that the phone is unlocked. */
    suspend fun settleOnceUnlocked() {
        while (vault.open() == null) delay(1.seconds)
        queue.settle()
    }

    /** See [History.stopExpecting]. It goes on when the screen is gone. */
    fun stopExpectingHistory() {
        appScope.launch { history.stopExpecting() }
    }

    init {
        // Only for the texts of the notifications, so that this is enough: it comes late to an app in the background, and not at all
        // for the lock of a work profile.
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    settle()
                }
            },
            IntentFilter(Intent.ACTION_USER_PRESENT),
        )
        appScope.launch(Dispatchers.IO) { history.deleteOldFiles() }
        (backend as? PushSource)?.let { source ->
            // UNDISPATCHED: subscribed before the mock's receiver can script a call in a cold process.
            appScope.launch(start = CoroutineStart.UNDISPATCHED) { source.pushes.collect(pushHandler::handle) }
        }
        appScope.launch {
            session.state.map { it is SessionState.LoggedIn && !it.signInAgain }.distinctUntilChanged().filter { it }.collect {
                RegisterDeviceWorker.enqueue(app)
                requestSync()
            }
        }
        appScope.launch {
            // After a sign-out the system asks later, when the data is gone; until then the state is already the new one.
            peopleChanges(session.state).collect { refreshPeopleDirectory(app) }
        }
        appScope.launch {
            // Without the first value: at the next start it has already been said.
            session.state.map { it is SessionState.LoggedIn && it.signInAgain }.distinctUntilChanged().drop(1).collect {
                if (it) notifications.showNotice(Notice.SIGN_IN_AGAIN) else notifications.cancelNotice(Notice.SIGN_IN_AGAIN)
            }
        }
    }
}

val Context.appContainer: AppContainer
    get() = (applicationContext as PhoneApplication).container
