package codes.thisguy.apps.flarephone.ui.call

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.OutcomeReceiver
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.TestApplication
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.telecom.CallNotifications
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallService
import codes.thisguy.apps.flarephone.telecom.FakeTelecom
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowTelecomManager

/** Telecom that takes the request to add a call and leaves the answer to the test. */
@Implements(TelecomManager::class)
class SilentTelecomShadow : ShadowTelecomManager() {
    @Implementation
    fun addCall(
        attributes: CallAttributes,
        executor: Executor,
        added: OutcomeReceiver<CallControl, CallException>,
        control: CallControlCallback,
        events: CallEventCallback,
    ) {
        requests += Request(attributes, control)
    }

    class Request(val attributes: CallAttributes, val control: CallControlCallback)

    companion object {
        val requests = mutableListOf<Request>()
    }
}

/** Records the channel of every notification the service posts. */
@Implements(Service::class)
class PostedShadow : ShadowService() {
    val channels = mutableListOf<String>()

    @Implementation
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        super.startForeground(id, notification, foregroundServiceType)
        channels += notification.channelId
    }
}

/** The call screen and the call service in the whole app, up to where Telecom comes in. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, shadows = [SilentTelecomShadow::class, PostedShadow::class])
class CallActivityTest {
    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val calls = app.container.callManager
    private lateinit var service: CallService

    private val phase get() = calls.current.value?.state?.value?.phase
    private val posted: Notification get() = shadowOf(service as Service).lastForegroundNotification

    @Before
    fun ring() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        installInertWorkManager(app) // signing in requests a sync
        runBlocking { app.container.session.login(GoogleAccount.idToken(app)) }
        SilentTelecomShadow.requests.clear()
        val call = QueueItem.CallStarted("c1", "line-1", CallDirection.INBOUND, "+12025550101", startedAt = 0)
        runBlocking { calls.onIncomingCall(call, null) }
        service = Robolectric.buildService(CallService::class.java).create().startCommand(0, 1).get()
    }

    private fun open(intent: Intent) = Robolectric.buildActivity(CallActivity::class.java, intent).setup()

    @Test
    fun `the service rings as phone call and takes the microphone once answered`() {
        assertEquals(CallNotifications.CHANNEL_INCOMING, posted.channelId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, service.foregroundServiceType)

        open(AppIntents.answerCall(app, "c1"))
        assertEquals(CallPhase.CONNECTING, phase)
        assertEquals(CallNotifications.CHANNEL_ONGOING, posted.channelId)

        assertEquals(true, service.enterMicrophone())
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            service.foregroundServiceType,
        )
    }

    @Test
    fun `the ringing notification is posted once, since a second post would stop the ring`() {
        val channels = Shadow.extract<PostedShadow>(service).channels
        calls.active!!.attachTelecom(FakeTelecom())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CallPhase.RINGING, phase)
        assertEquals(listOf(CallNotifications.CHANNEL_INCOMING), channels)

        calls.answer("c1")
        assertEquals(listOf(CallNotifications.CHANNEL_INCOMING, CallNotifications.CHANNEL_ONGOING), channels.distinct())
        assertEquals(1, channels.count { it == CallNotifications.CHANNEL_INCOMING })
    }

    @Test
    fun `the call is added to telecom under the account of the app, and an answer there connects it`() {
        val request = SilentTelecomShadow.requests.single()
        assertEquals(CallAttributes.DIRECTION_INCOMING, request.attributes.direction)
        assertEquals("tel:%2B12025550101", request.attributes.address.toString())
        val telecom = app.getSystemService(TelecomManager::class.java)
        val account = telecom.getPhoneAccount(request.attributes.phoneAccountHandle)
        assertEquals(
            PhoneAccount.CAPABILITY_SELF_MANAGED or PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS,
            account.capabilities,
        )

        var completed = false
        request.control.onAnswer(CallAttributes.AUDIO_CALL) { completed = it }
        assertEquals(true, completed)
        assertEquals(CallPhase.CONNECTING, phase)
        assertEquals(AppIntents.CALL_ACTIVITY, shadowOf(app).nextStartedActivity.component?.className)
    }

    @Test
    fun `the service stops when the call ends`() {
        calls.active!!.hangup()
        assertEquals(true, shadowOf(service as Service).isStoppedBySelf)
        assertEquals(true, shadowOf(service as Service).isForegroundStopped)
    }

    @Test
    fun `a refused microphone is reported and leaves the service a phone call`() {
        shadowOf(service as Service).setThrowInStartForeground(SecurityException("refused"))
        assertEquals(false, service.enterMicrophone())
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, service.foregroundServiceType)
    }

    @Test
    fun `the call screen answers only for the ringing call, also when it is already open`() {
        val screen = open(AppIntents.answerCall(app, "an-earlier-call"))
        assertEquals(CallPhase.RINGING, phase)
        screen.newIntent(AppIntents.callScreen(app))
        assertEquals(CallPhase.RINGING, phase)

        screen.newIntent(AppIntents.answerCall(app, "c1"))
        assertEquals(CallPhase.CONNECTING, phase)
    }
}
