package codes.thisguy.apps.flarephone.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.Line
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import codes.thisguy.apps.flarephone.telecom.FakeBackend
import codes.thisguy.apps.flarephone.telecom.FakeCallDao
import codes.thisguy.apps.flarephone.telecom.FakeCallHost
import codes.thisguy.apps.flarephone.telecom.FakeMedia
import codes.thisguy.apps.flarephone.telecom.FakeNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmergencyNumberShadow::class])
class MainViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val line = Line("l1", "+442079460000", "GB", "Work")
    private val session = FakeSession(listOf(line))
    private val names = object : ContactNames {
        override val version = MutableStateFlow(0)
        override suspend fun nameFor(number: String) = "Grace".takeIf { number == "+442079460018" }
        override fun refresh() = Unit
    }

    private val host = FakeCallHost()
    private val calls = CallManager(
        CoroutineScope(Dispatchers.Unconfined), FakeBackend(), { FakeMedia() }, FakeCallDao(), FakeNotifications(), host,
    )
    private val placed get() = calls.current.value?.state?.value

    private fun viewModel(notifications: Boolean = true): MainViewModel {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        if (notifications) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        return MainViewModel(session, calls, CallingSetup(app, session), names)
    }

    @Test
    fun `a call is placed on the line, with the contact name, and shown`() = runTest {
        val viewModel = viewModel()
        viewModel.placeCall("020 7946 0018")
        assertEquals("l1", placed?.lineId)
        assertEquals("+442079460018", placed?.remoteNumber)
        assertEquals("Grace", placed?.displayName)
        assertEquals(MainEvent.ShowCall, viewModel.events.first())
    }

    @Test
    fun `without a line there are no calls and no texts`() = runTest {
        session.state.value = session.loggedIn.copy(lines = emptyList(), selectedLineId = "l1")
        val viewModel = viewModel()
        viewModel.placeCall("+442079460958")
        assertEquals(MainEvent.Notice(R.string.error_no_line), viewModel.events.first())
        viewModel.openThread(listOf("+442079460958"))
        assertEquals(MainEvent.Notice(R.string.error_no_line), viewModel.events.first())
        assertNull(placed)
    }

    @Test
    fun `without a permission nothing is dialled and the user is told`() = runTest {
        val viewModel = viewModel(notifications = false)
        viewModel.placeCall("+442079460958")
        assertEquals(MainEvent.PermissionMissing, viewModel.events.first())
        assertNull(placed)
    }

    @Test
    fun `without a token nothing is dialled and the user is told why`() = runTest {
        val viewModel = viewModel()
        session.state.value = session.loggedIn.copy(signInAgain = true)
        viewModel.placeCall("+442079460958")
        assertEquals(MainEvent.Notice(R.string.sign_in_again), viewModel.events.first())
        assertNull(placed)
    }

    @Test
    fun `an ongoing call is shown instead of placing a second one`() = runTest {
        val viewModel = viewModel()
        calls.placeCall("l1", "+442079460018", null)
        viewModel.placeCall("+442079460958")
        assertEquals(MainEvent.ShowCall, viewModel.events.first())
        assertEquals("+442079460018", placed?.remoteNumber)
        assertEquals(1, host.serviceStarts)
    }

    @Test
    fun `a call that just ended does not block the next one`() {
        val viewModel = viewModel()
        calls.placeCall("l1", "+442079460018", null)
        calls.active!!.hangup()
        viewModel.placeCall("+442079460958")
        assertEquals("+442079460958", placed?.remoteNumber)
    }

    @Test
    fun `emergency numbers are handed to Telecom, also without the other permissions and during a call`() {
        knowEmergencyNumber("911")
        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE)
        calls.placeCall("l1", "+442079460018", null)
        viewModel(notifications = false).placeCall("911")
        val telecom = shadowOf(app.getSystemService(TelecomManager::class.java))
        assertEquals("tel:911", telecom.allOutgoingCalls.single().address.toString())
        assertEquals("+442079460018", placed?.remoteNumber)
    }

    @Test
    fun `an emergency number is refused if Telecom may not be asked`() = runTest {
        knowEmergencyNumber("911")
        val viewModel = viewModel()
        viewModel.placeCall("911")
        assertEquals(MainEvent.Notice(R.string.error_emergency_number), viewModel.events.first())
        assertNull(placed)
    }

    private fun knowEmergencyNumber(number: String) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING, true)
        EmergencyNumberShadow.numbers = setOf(number)
    }

    @Test
    fun `service codes are not dialled`() = runTest {
        val viewModel = viewModel()
        viewModel.placeCall("*67#")
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
        assertNull(placed)
    }

    @Test
    fun `short codes get texts, but no calls`() = runTest {
        val viewModel = viewModel()
        viewModel.placeCall("72345")
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
        assertNull(placed)
        viewModel.openThread(listOf("72345"))
        assertEquals(MainEvent.OpenThread("l1:72345", null), viewModel.events.first())
    }

    @Test
    fun `a thread is opened with the numbers in wire form`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("020 7946 0958", "+442079460958", "+442079460018"), "hi")
        assertEquals(MainEvent.OpenThread("l1:+442079460018,+442079460958", "hi"), viewModel.events.first())
    }

    @Test
    fun `the line itself is not a recipient`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("020 7946 0000", "+442079460018"))
        assertEquals(MainEvent.OpenThread("l1:+442079460018", null), viewModel.events.first())

        viewModel.openThread(listOf(line.number))
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
    }

    @Test
    fun `one invalid recipient stops the whole message`() = runTest {
        val viewModel = viewModel()
        viewModel.openThread(listOf("+442079460958", "0"))
        assertEquals(MainEvent.Notice(R.string.error_invalid_number), viewModel.events.first())
    }
}
