package codes.thisguy.apps.flarephone

import android.app.Application
import android.content.Context
import androidx.work.ExistingWorkPolicy
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendModule
import codes.thisguy.apps.flarephone.backend.BackupModule
import codes.thisguy.apps.flarephone.backend.DriveFiles
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.PlayIntegrity
import codes.thisguy.apps.flarephone.backend.PushSource
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.backend.backendClient
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.Backup
import codes.thisguy.apps.flarephone.data.BackupPasskey
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.DefaultSessionRepository
import codes.thisguy.apps.flarephone.data.KeyTransfer
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.Restore
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.Sync
import codes.thisguy.apps.flarephone.data.SystemContactNames
import codes.thisguy.apps.flarephone.media.WebRtcMediaEngine
import codes.thisguy.apps.flarephone.push.BackupWorker
import codes.thisguy.apps.flarephone.push.DefaultAppNotifications
import codes.thisguy.apps.flarephone.push.PushHandler
import codes.thisguy.apps.flarephone.push.RegisterDeviceWorker
import codes.thisguy.apps.flarephone.push.RestoreWorker
import codes.thisguy.apps.flarephone.push.SyncWorker
import codes.thisguy.apps.flarephone.telecom.AndroidCallHost
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The object graph, in dependency order. Created once in [PhoneApplication]. */
class AppContainer(private val app: Application) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val identity = Identity(File(app.noBackupFilesDir, "identity.json"))
    val backend: BackendApi =
        BackendModule.create(app, backendClient(identity, logging = BuildConfig.DEBUG) { tokens.tokenAfter(it) })
    private val tokens: TokenRenewal = TokenRenewal(identity, backend)
    private val db = AppDatabase.create(app)
    val calls: CallDao = db.callDao()
    val notifications: AppNotifications = DefaultAppNotifications(app)
    val contactNames: ContactNames = SystemContactNames(app)
    val drive: DriveFiles = BackupModule.drive(app, owner = { checkNotNull(db.stateDao().get()).email })
    val session: SessionRepository = DefaultSessionRepository(
        db, backend, identity, appScope, drive, integrityToken = { PlayIntegrity.token(app, it) },
        forgetGoogleAccount = { GoogleAccount.forget(app) }, eraseAppData = { eraseAppData(app) },
    )
    private val requestSync: () -> Unit = { SyncWorker.enqueue(app) }
    private val upToDate: suspend () -> Unit = {
        SyncWorker.scheduleNext(app)
        if (db.stateDao().get()?.let { Backup.isDue(it) } == true) BackupWorker.enqueue(app)
    }
    val messages = MessageRepository(app, db, notifications, appScope, requestSync)
    private val queue = QueueStore(db, identity, notifications, contactNames)
    val sync = Sync(app, db, backend, identity, tokens, queue, upToDate)
    val backup = Backup(app, db, identity, backend, drive)
    val restore = Restore(app, db, identity, backend, drive, backup, notifications, requestSync)
    val keyTransfer = KeyTransfer(identity, drive, backup, restore, requestRestore = ::backUpNow)
    val backupPasskey = BackupPasskey(db, identity, drive, BackupModule.passkeys, backup, restore, requestRestore = ::backUpNow)
    val callingSetup = CallingSetup(app, session)
    val callHost = AndroidCallHost(app, callingSetup)

    /** Main thread only. */
    val callManager = CallManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), backend, { WebRtcMediaEngine(app) }, calls,
        notifications, callHost,
    )
    val pushHandler = PushHandler(
        session, identity, db, queue, contactNames,
        // Returns once the call service has been started: FCM keeps the process awake only that long.
        ring = { call, name -> withContext(Dispatchers.Main.immediate) { callManager.onIncomingCall(call, name) } },
        upToDate, requestSync,
    )

    /** The user may have changed what a backup needs. */
    fun checkBackup() {
        appScope.launch { if (backup.check()) backUpNow() }
    }

    /** Does not wait for the charger. */
    fun backUpNow() = RestoreWorker.enqueue(app, ExistingWorkPolicy.REPLACE)

    init {
        (backend as? PushSource)?.let { source ->
            // UNDISPATCHED: subscribed before the mock's receiver can script a call in a cold process.
            appScope.launch(start = CoroutineStart.UNDISPATCHED) { source.pushes.collect(pushHandler::handle) }
        }
        appScope.launch {
            session.state.map { it is SessionState.LoggedIn && !it.signInAgain }.distinctUntilChanged().filter { it }.collect {
                RegisterDeviceWorker.enqueue(app)
                requestSync()
                if (Restore.isDue(db)) RestoreWorker.enqueue(app)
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
