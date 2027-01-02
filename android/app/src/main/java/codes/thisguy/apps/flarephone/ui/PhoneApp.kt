package codes.thisguy.apps.flarephone.ui

import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.CodeScanner
import codes.thisguy.apps.flarephone.data.BackupProblem
import codes.thisguy.apps.flarephone.data.PasskeyTask
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.ui.common.AppNavHost
import codes.thisguy.apps.flarephone.ui.common.RequestPermissions
import codes.thisguy.apps.flarephone.ui.common.appSettings
import codes.thisguy.apps.flarephone.ui.common.appViewModel
import codes.thisguy.apps.flarephone.ui.common.callerName
import codes.thisguy.apps.flarephone.ui.keypad.KeypadScreen
import codes.thisguy.apps.flarephone.ui.keypad.dialled
import codes.thisguy.apps.flarephone.ui.login.LoginScreen
import codes.thisguy.apps.flarephone.ui.login.loginViewModel
import codes.thisguy.apps.flarephone.ui.messages.ConversationsScreen
import codes.thisguy.apps.flarephone.ui.messages.ConversationsViewModel
import codes.thisguy.apps.flarephone.ui.messages.NewMessageDialog
import codes.thisguy.apps.flarephone.ui.messages.ThreadScreen
import codes.thisguy.apps.flarephone.ui.pair.PasskeyDialog
import codes.thisguy.apps.flarephone.ui.pair.PasskeyStep
import codes.thisguy.apps.flarephone.ui.pair.PasskeyViewModel
import codes.thisguy.apps.flarephone.ui.pair.ReceiveKeyScreen
import codes.thisguy.apps.flarephone.ui.pair.SendKeyDialog
import codes.thisguy.apps.flarephone.ui.pair.SendKeyViewModel
import codes.thisguy.apps.flarephone.ui.recents.RecentsScreen
import codes.thisguy.apps.flarephone.ui.settings.SettingsScreen
import java.io.IOException
import kotlinx.coroutines.launch

private object Routes {
    const val KEYPAD = "keypad"
    const val RECENTS = "recents"
    const val MESSAGES = "messages"
    const val SETTINGS = "settings"
    const val RECEIVE_KEY = "receiveKey"
    const val ARG_CONVERSATION = "conversationId"
    const val ARG_DRAFT = "draft"
    const val THREAD = "thread/{$ARG_CONVERSATION}?$ARG_DRAFT={$ARG_DRAFT}"

    fun thread(conversationId: String, draft: String?): String =
        "thread/${Uri.encode(conversationId)}" + (draft?.let { "?$ARG_DRAFT=${Uri.encode(it)}" } ?: "")
}

private data class Tab(val route: String, val label: Int, @DrawableRes val icon: Int)

private val TABS = listOf(
    Tab(Routes.KEYPAD, R.string.tab_keypad, R.drawable.ic_dialpad),
    Tab(Routes.RECENTS, R.string.tab_recents, R.drawable.ic_history),
    Tab(Routes.MESSAGES, R.string.tab_messages, R.drawable.ic_message),
    Tab(Routes.SETTINGS, R.string.tab_settings, R.drawable.ic_settings),
)

@Composable
fun PhoneApp(destination: IntentDestination?, onDestinationHandled: () -> Unit) {
    val mainViewModel = appViewModel { MainViewModel(it.session, it.callManager, it.callingSetup, it.contactNames) }
    val session by mainViewModel.session.collectAsStateWithLifecycle()

    val login = loginViewModel()
    val loginState by login.state.collectAsStateWithLifecycle()
    val activity = checkNotNull(LocalActivity.current)
    val passkey = appViewModel {
        PasskeyViewModel(
            it.backupPasskey::protect,
            locked = { it.backup.problem.value.let { problem -> problem == BackupProblem.NoPasskey(locked = true) || problem == BackupProblem.KeyReplaced } },
        )
    }
    val passkeyStep by passkey.step.collectAsStateWithLifecycle()
    // Not part of the sign-in: whatever comes of it, the user is signed in.
    LaunchedEffect(loginState.signedIn) {
        if (!loginState.signedIn) return@LaunchedEffect
        passkey.start(activity, quiet = true)
        login.onPasskeyAsked()
    }

    val signInAgain = (session as? SessionState.LoggedIn)?.signInAgain == true
    var signingInAgain by rememberSaveable(signInAgain) { mutableStateOf(false) }

    val open = session is SessionState.LoggedIn && !signingInAgain
    // One question after the other.
    RequestPermissions(enabled = open && !loginState.loading && !loginState.signedIn && passkeyStep != PasskeyStep.Working)
    if (open) {
        MainScaffold(mainViewModel, passkey, signInAgain, onSignIn = { signingInAgain = true }, destination, onDestinationHandled)
    } else {
        // A pending destination survives the login screen and is routed once signed in. Not a call: nobody expects it by then.
        LaunchedEffect(destination) { if (destination is IntentDestination.Call) onDestinationHandled() }
        LoginScreen(login)
        BackHandler(enabled = signingInAgain) { signingInAgain = false }
    }
}

@Composable
private fun MainScaffold(
    mainViewModel: MainViewModel,
    passkey: PasskeyViewModel,
    signInAgain: Boolean,
    onSignIn: () -> Unit,
    destination: IntentDestination?,
    onDestinationHandled: () -> Unit,
) {
    val context = LocalContext.current
    // Configuration-aware (unlike context.getString); read at event time inside the long-lived collector.
    val resources by rememberUpdatedState(LocalResources.current)
    val navController = rememberNavController()
    var dialled by rememberSaveable { mutableStateOf("") }
    val conversationsViewModel = appViewModel { ConversationsViewModel(it.messages, it.contactNames) }
    val sendKey = appViewModel { SendKeyViewModel(CodeScanner::scan, it.keyTransfer::send, it::checkBackup) }
    val snackbar = remember { SnackbarHostState() }
    val passkeyStep by passkey.step.collectAsStateWithLifecycle()
    val problem by context.appContainer.backup.problem.collectAsStateWithLifecycle()
    val backupProblem = problem.takeIf { passkeyStep != PasskeyStep.Working }
    val latestCall by mainViewModel.call.collectAsStateWithLifecycle(null)
    val conversations by conversationsViewModel.conversations.collectAsStateWithLifecycle()
    val unread = conversations.orEmpty().sumOf { it.item.unreadCount }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    var newMessageDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var showNewMessage by rememberSaveable { mutableStateOf(false) }

    val onReceiveKey = { navController.navigate(Routes.RECEIVE_KEY) { launchSingleTop = true } }

    LaunchedEffect(mainViewModel, navController) {
        mainViewModel.events.collect { event ->
            when (event) {
                is MainEvent.OpenThread ->
                    navController.navigate(Routes.thread(event.conversationId, event.draft)) { launchSingleTop = true }
                // Shown in its own coroutine: showSnackbar suspends until dismissal and must not delay later events.
                is MainEvent.Notice -> launch { snackbar.showSnackbar(resources.getString(event.message)) }
                MainEvent.ShowCall -> context.startActivity(AppIntents.callScreen(context))
                MainEvent.PermissionMissing -> launch {
                    val result = snackbar.showSnackbar(
                        resources.getString(R.string.error_permissions),
                        actionLabel = resources.getString(R.string.tab_settings),
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) context.startActivity(appSettings(context))
                }
            }
        }
    }

    LaunchedEffect(destination) {
        when (destination) {
            null -> return@LaunchedEffect
            is IntentDestination.Dial -> {
                if (destination.number.isNotEmpty()) dialled = dialled(destination.number)
                navController.navigateToTab(Routes.KEYPAD)
            }
            is IntentDestination.Call -> mainViewModel.placeCall(destination.number)
            // An unknown call (e.g. app data cleared) still lands on the dial pad.
            is IntentDestination.CallBack -> {
                dialled = dialled(context.appContainer.calls.byTelecomId(destination.telecomId)?.remoteNumber.orEmpty())
                navController.navigateToTab(Routes.KEYPAD)
            }
            is IntentDestination.Compose ->
                if (destination.recipients.isEmpty()) {
                    navController.navigateToTab(Routes.MESSAGES)
                    newMessageDraft = destination.body
                    showNewMessage = true
                } else {
                    mainViewModel.openThread(destination.recipients, destination.body)
                }
            is IntentDestination.Conversation ->
                navController.navigate(Routes.thread(destination.conversationId, null)) { launchSingleTop = true }
            IntentDestination.Recents -> navController.navigateToTab(Routes.RECENTS)
            IntentDestination.GetKey -> onReceiveKey()
            is IntentDestination.SendKey -> sendKey.ask(destination.link)
        }
        onDestinationHandled()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (TABS.any { it.route == currentRoute }) {
                NavigationBar {
                    TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = { navController.navigateToTab(tab.route) },
                            icon = {
                                if (tab.route == Routes.MESSAGES && unread > 0) {
                                    BadgedBox(badge = { Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) {
                                        Icon(painterResource(tab.icon), contentDescription = null)
                                    }
                                } else {
                                    Icon(painterResource(tab.icon), contentDescription = null)
                                }
                            },
                            label = { Text(stringResource(tab.label), maxLines = 1) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val call = latestCall?.takeIf { it.phase != CallPhase.ENDED }
            if (call != null) {
                ReturnToCallBar(call, onClick = { context.startActivity(AppIntents.callScreen(context)) })
            } else if (signInAgain) {
                ProblemBar(stringResource(R.string.sign_in_again), stringResource(R.string.login_google), onSignIn)
            } else {
                backupProblem?.let {
                    val activity = checkNotNull(LocalActivity.current)
                    BackupBar(it, onPasskey = { passkey.start(activity) }, onReceiveKey, onError = { mainViewModel.notify(R.string.error_generic) })
                }
            }
            AppNavHost(
                navController = navController,
                startDestination = Routes.KEYPAD,
                modifier = Modifier.weight(1f).then(
                    // The banner already sits under the status bar; screens below must not pad for it again.
                    if (call != null || signInAgain || backupProblem != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier,
                ),
            ) {
                screen(Routes.KEYPAD) {
                    KeypadScreen(
                        dialled,
                        onChange = { change -> dialled = change(dialled) },
                        onCall = { mainViewModel.placeCall(dialled) },
                    )
                }
                screen(Routes.RECENTS) {
                    RecentsScreen(
                        onCall = mainViewModel::placeCall,
                        onMessage = { mainViewModel.openThread(listOf(it)) },
                    )
                }
                screen(Routes.MESSAGES) {
                    ConversationsScreen(
                        onOpen = { id -> navController.navigate(Routes.thread(id, null)) { launchSingleTop = true } },
                        onNewMessage = {
                            newMessageDraft = null
                            showNewMessage = true
                        },
                    )
                }
                screen(Routes.SETTINGS) {
                    SettingsScreen(
                        onReceiveKey = onReceiveKey,
                        onSendKey = { sendKey.scan(context) },
                        onNotice = mainViewModel::notify,
                    )
                }
                screen(Routes.RECEIVE_KEY) {
                    val activity = checkNotNull(LocalActivity.current)
                    ReceiveKeyScreen(
                        onBack = { navController.popBackStack() },
                        onPasskey = {
                            // One way at a time: this makes the code useless.
                            navController.popBackStack()
                            passkey.start(activity, PasskeyTask.OPEN_OTHER)
                        },
                    )
                }
                screen(
                    route = Routes.THREAD,
                    arguments = listOf(
                        navArgument(Routes.ARG_CONVERSATION) { type = NavType.StringType },
                        navArgument(Routes.ARG_DRAFT) {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) { entry ->
                    val conversationId = entry.arguments?.getString(Routes.ARG_CONVERSATION).orEmpty()
                    ThreadScreen(
                        conversationId = conversationId,
                        draft = entry.arguments?.getString(Routes.ARG_DRAFT),
                        onBack = { navController.popBackStack() },
                        onCall = mainViewModel::placeCall,
                    )
                }
            }
        }
    }

    SendKeyDialog(sendKey)
    PasskeyDialog(passkey, onReceiveKey)
    if (showNewMessage) {
        NewMessageDialog(
            onDismiss = { showNewMessage = false },
            onConfirm = { recipients ->
                showNewMessage = false
                mainViewModel.openThread(recipients, newMessageDraft)
            },
        )
    }
}

internal fun NavHostController.navigateToTab(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun ReturnToCallBar(call: CallUiState, onClick: () -> Unit) {
    val text = stringResource(R.string.call_return_banner, callerName(call.displayName, call.remoteNumber))
    Bar(text, R.drawable.ic_call, MaterialTheme.colorScheme.primary, stringResource(R.string.call_return), onClick)
}

@Composable
private fun BackupBar(problem: BackupProblem, onPasskey: () -> Unit, onReceiveKey: () -> Unit, onError: () -> Unit) {
    val context = LocalContext.current
    val container = context.appContainer
    val scope = rememberCoroutineScope()
    val askForDrive = rememberLauncherForActivityResult(StartIntentSenderForResult()) { container.checkBackup() }

    fun allowDrive() {
        val account = (container.session.state.value as? SessionState.LoggedIn)?.account ?: return
        scope.launch {
            try {
                val question = container.drive.permission(account.email)
                if (question == null) container.checkBackup() else askForDrive.launch(IntentSenderRequest.Builder(question.intentSender).build())
            } catch (e: IOException) {
                onError()
            }
        }
    }

    val text = when (problem) {
        is BackupProblem.NoPasskey -> stringResource(if (problem.locked) R.string.backup_locked else R.string.backup_no_passkey)
        BackupProblem.KeyReplaced -> stringResource(R.string.backup_key_replaced)
        BackupProblem.DriveNotAllowed -> stringResource(R.string.backup_drive_not_allowed)
        is BackupProblem.Overdue -> stringResource(R.string.backup_overdue, DateUtils.formatDateTime(context, problem.since, DateUtils.FORMAT_SHOW_DATE))
    }
    ProblemBar(text, stringResource(R.string.backup_fix)) {
        when (problem) {
            is BackupProblem.NoPasskey -> onPasskey()
            BackupProblem.KeyReplaced -> onReceiveKey()
            BackupProblem.DriveNotAllowed -> allowDrive()
            is BackupProblem.Overdue -> container.backUpNow()
        }
    }
}

@Composable
private fun ProblemBar(text: String, action: String, onClick: () -> Unit) =
    Bar(text, R.drawable.ic_error_outline, MaterialTheme.colorScheme.errorContainer, action, onClick)

/** Across the top of the app; it does [action] when tapped. */
@Composable
private fun Bar(text: String, @DrawableRes icon: Int, color: Color, action: String, onClick: () -> Unit) {
    Surface(color = color, modifier = Modifier.fillMaxWidth().clickable(onClickLabel = action, onClick = onClick)) {
        Row(Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}
