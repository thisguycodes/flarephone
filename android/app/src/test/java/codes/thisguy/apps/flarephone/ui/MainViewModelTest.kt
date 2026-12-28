package codes.thisguy.apps.flarephone.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.backend.LineCapabilities
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [EmergencyNumberShadow::class])
class MainViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val line = Line("l1", "+442079460000", "GB", "Work", LineCapabilities(voice = true, sms = true, mms = false))
    private val session = object : SessionRepository {
        override val state = MutableStateFlow<SessionState>(SessionState.LoggedIn(Account("u", "User", listOf(line)), "l1"))
        override val selectedLine: Line? = line
        override suspend fun login(username: String, password: String) = Unit
        override suspend fun logout() = Unit
        override suspend fun refreshAccount() = Unit
        override suspend fun selectLine(lineId: String) = Unit
    }
    private val threads = mutableListOf<Any?>()
    private val messages = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MessageRepository::class.java)) { _, method, args ->
        when (method.name) {
            "conversationFor" -> "thread".also { threads.add(args[1]) }
            else -> error("Unexpected ${method.name}")
        }
    } as MessageRepository
    private val names = object : ContactNames {
        override val version = MutableStateFlow(0)
        override suspend fun nameFor(number: String) = "Grace".takeIf { number == "+442079460018" }
        override fun refresh() = Unit
    }

    private val activeCall = MutableStateFlow<CallUiState?>(null)
    private val placed = mutableListOf<List<Any?>>()
    private val calls = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CallManager::class.java)) { _, method, args ->
        when (method.name) {
            "getCall" -> activeCall
            "placeCall" -> placed.add(args.toList()).let { }
            else -> error("Unexpected ${method.name}")
        }
    } as CallManager

    private fun viewModel(notifications: Boolean = true): MainViewModel {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        if (notifications) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        return MainViewModel(session, messages, calls, CallingSetup(app, session), names)
    }

    private fun call(phase: CallPhase) = CallUiState("c1", CallDirection.OUTBOUND, "l1", "+442079460000", null, phase)

    @Test
    fun `a call is placed on the line and shown`() = runTest {
        val viewModel = viewModel()
        viewModel.placeCall("020 7946 0958", "Ada")
        assertEquals(listOf(listOf("l1", "+442079460958", "Ada")), placed)
        assertEquals(MainEvent.ShowCall, viewModel.events.first())
    }

    @Test
    fun `without a given name the contact name is used`() {
        viewModel().placeCall("020 7946 0018", null)
        assertEquals(listOf(listOf("l1", "+442079460018", "Grace")), placed)
    }

    @Test
    fun `without complete setup the user is led there and nothing is dialled`() = runTest {
        val viewModel = viewModel(notifications = false)
        viewModel.placeCall("+442079460958", null)
        assertEquals(MainEvent.ShowSetup, viewModel.events.first())
        assertTrue(placed.isEmpty())
    }

    @Test
    fun `an ongoing call is shown instead of placing a second one`() = runTest {
        val viewModel = viewModel()
        activeCall.value = call(CallPhase.ACTIVE)
        viewModel.placeCall("+442079460958", null)
        assertEquals(MainEvent.ShowCall, viewModel.events.first())
        assertTrue(placed.isEmpty())
    }

    @Test
    fun `a call that just ended does not block the next one`() {
        val viewModel = viewModel()
        activeCall.value = call(CallPhase.ENDED)
        viewModel.placeCall("+442079460958", null)
        assertEquals(1, placed.size)
    }

    @Test
    fun `emergency numbers go to the phone's own dialer, also before the setup is done and during a call`() = runTest {
        knowEmergencyNumber("911")
        shadowOf(app.getSystemService(TelecomManager::class.java)).setSystemDialerPackage("com.example.dialer")
        activeCall.value = call(CallPhase.ACTIVE)
        val viewModel = viewModel(notifications = false)
        viewModel.placeCall("911", null)
        val intent = (viewModel.events.first() as MainEvent.OpenDialer).intent
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("com.example.dialer", intent.`package`)
        assertEquals("tel:911", intent.dataString)
        assertTrue(placed.isEmpty())
    }

    @Test
    fun `without a system dialer an emergency number is refused`() = runTest {
        knowEmergencyNumber("911")
        shadowOf(app.getSystemService(TelecomManager::class.java)).setSystemDialerPackage(null)
        val viewModel = viewModel()
        viewModel.placeCall("911", null)
        assertEquals(MainEvent.Notice(R.string.error_emergency_number), viewModel.events.first())
        assertTrue(placed.isEmpty())
    }

    private fun knowEmergencyNumber(number: String) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING, true)
        EmergencyNumberShadow.numbers = setOf(number)
    }

    @Test
    fun `service codes are not dialled`() = runTest {
        val viewModel = viewModel()
        viewModel.placeCall("*67#", null)
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
        assertTrue(placed.isEmpty())
    }

    @Test
    fun `a thread is opened with the numbers in wire form`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("020 7946 0958", "+442079460958", "+442079460018"), "hi")
        assertEquals(MainEvent.OpenThread("thread", "hi"), viewModel.events.first())
        assertEquals(listOf<Any?>(listOf("+442079460958", "+442079460018")), threads)
    }

    @Test
    fun `the line itself is not a recipient`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("020 7946 0000", "+442079460018"))
        assertEquals(MainEvent.OpenThread("thread", null), viewModel.events.first())
        assertEquals(listOf<Any?>(listOf("+442079460018")), threads)

        viewModel.openThread(listOf(line.number))
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
        assertEquals(1, threads.size)
    }

    @Test
    fun `one invalid recipient stops the whole message`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("+442079460958", "0"))
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
        assertTrue(threads.isEmpty())
    }
}
