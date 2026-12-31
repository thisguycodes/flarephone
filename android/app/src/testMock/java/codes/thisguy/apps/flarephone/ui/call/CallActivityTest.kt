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
import android.telecom.TelecomManager
import codes.thisguy.apps.flarephone.AppIntents
import codes.thisguy.apps.flarephone.PhoneApplication
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.telecom.AnswerSource
import codes.thisguy.apps.flarephone.telecom.CallNotifications
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.telecom.CallService
import codes.thisguy.apps.flarephone.telecom.DefaultCallManager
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

/** Telecom that takes the request to add a call and never calls back. */
@Implements(TelecomManager::class)
class SilentTelecomShadow : ShadowTelecomManager() {
    @Implementation
    fun addCall(
        attributes: CallAttributes,
        executor: Executor,
        added: OutcomeReceiver<CallControl, CallException>,
        control: CallControlCallback,
        events: CallEventCallback,
    ) = Unit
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
@Config(application = PhoneApplication::class, shadows = [SilentTelecomShadow::class, PostedShadow::class])
class CallActivityTest {
    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val calls = app.container.callManager
    private lateinit var service: CallService

    private val phase get() = calls.call.value?.phase
    private val posted: Notification get() = shadowOf(service as Service).lastForegroundNotification

    @Before
    fun ring() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        installInertWorkManager(app) // signing in requests a sync
        runBlocking { app.container.session.login("user", "password") }
        calls.onIncomingCallPush(PushPayload.IncomingCall("c1", "user-1", "line-1", "+12025550101", null, 30_000))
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
        (calls as DefaultCallManager).activeSession!!.attachTelecom(FakeTelecom())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CallPhase.RINGING, phase)
        assertEquals(listOf(CallNotifications.CHANNEL_INCOMING), channels)

        calls.answer("c1", AnswerSource.SCREEN)
        assertEquals(listOf(CallNotifications.CHANNEL_INCOMING, CallNotifications.CHANNEL_ONGOING), channels.distinct())
        assertEquals(1, channels.count { it == CallNotifications.CHANNEL_INCOMING })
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
