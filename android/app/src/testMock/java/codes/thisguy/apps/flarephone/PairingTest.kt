package codes.thisguy.apps.flarephone

import android.app.Activity
import android.app.KeyguardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.WindowManager.LayoutParams
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.FakeBackendApi
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.telecom.CallPhase
import codes.thisguy.apps.flarephone.ui.MainActivity
import codes.thisguy.apps.flarephone.ui.common.CALL_PERMISSIONS
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBiometricPrompt
import org.robolectric.util.ReflectionHelpers

private const val QUESTION = "Send your messages to this phone?"

/** The two sides on the screen. The mock plays the other phone each time. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairingTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val container = app.container
    private val newPhone = (container.backend as FakeBackendApi).newPhone
    private val code = PairingCode(newPhone.publicKey)

    /** As a camera app does it: no app is named. */
    private val link = Intent(Intent.ACTION_VIEW, Uri.parse(PairingCode.ADDRESS + code.digits + "000"))
        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Stands in for the phone's Downloads. */
    class Downloads : ContentProvider() {
        private val file get() = File(context!!.cacheDir, "download")
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = Uri.withAppendedPath(uri, "1")
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    }

    @Before
    fun signIn(): Unit = runBlocking {
        installInertWorkManager(app)
        shadowOf(app).grantPermissions(*CALL_PERMISSIONS)
        Robolectric.setupContentProvider(Downloads::class.java, "media")
        // It remembers the folders of the test before.
        ReflectionHelpers.getStaticField<HashMap<*, *>>(FileProvider::class.java, "sCache").clear()
        container.session.login(GoogleAccount.idToken(app))
        assertTrue(container.sync.run())
    }

    private fun waitFor(text: String) = compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()

    private fun openSettings(row: String) {
        tap("Settings")
        compose.onNodeWithText(row).performScrollTo().performClick()
    }

    private fun read(picture: Bitmap): String {
        val pixels = IntArray(picture.width * picture.height)
        picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
        val source = RGBLuminanceSource(picture.width, picture.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    @Test
    fun `the code on the screen protects itself, and the chosen file brings the messages`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun window() = LayoutParams().also { copy -> scenario.onActivity { copy.copyFrom(it.window.attributes) } }
            openSettings("Get messages from another phone")
            compose.waitUntilAtLeastOneExists(hasContentDescription("Code for your other phone"), 10_000)
            compose.onNodeWithText("Point the camera of your other phone at this code.").assertIsDisplayed()
            val flags = LayoutParams.FLAG_SECURE or LayoutParams.FLAG_KEEP_SCREEN_ON
            assertEquals(flags to LayoutParams.BRIGHTNESS_OVERRIDE_FULL, window().let { (it.flags and flags) to it.screenBrightness })
            val shown = read(compose.onNodeWithContentDescription("Code for your other phone").performScrollTo().captureToImage().asAndroidBitmap())
            assertTrue(container.history.isOwn(PairingCode.parse(shown)!!))

            // The code is the same after a rotation, and the file still fits.
            scenario.recreate()
            compose.waitUntilAtLeastOneExists(hasContentDescription("Code for your other phone"), 10_000)
            compose.onNodeWithText("Choose the file").performScrollTo().performClick()
            lateinit var picker: Intent
            scenario.onActivity { activity ->
                picker = shadowOf(activity).nextStartedActivityForResult.intent
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.action)
                shadowOf(activity).receiveResult(picker, Activity.RESULT_OK, Intent().setData(Uri.parse("content://media/external/downloads/1")))
            }
            waitFor("Your messages are on this phone now.")
            assertEquals(0 to LayoutParams.BRIGHTNESS_OVERRIDE_NONE, window().let { (it.flags and flags) to it.screenBrightness })
            tap("Done")
            tap("Messages")
            waitFor("Not any more.")
        }
    }

    private fun sharedFile(): ByteArray {
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals("Choose your new phone with Quick Share.", chooser.getStringExtra(Intent.EXTRA_METADATA_TEXT))
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals(listOf(uri), List(chooser.clipData!!.itemCount) { chooser.clipData!!.getItemAt(it).uri })
        assertEquals("Flarephone messages", uri.lastPathSegment!!.substringAfterLast('/'))
        return app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
    }

    @Test
    fun `a code scanned in the app is asked about, then the share window gets the file`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openSettings("Send messages to another phone")
            waitFor(QUESTION)
            tap("Cancel")
            compose.onNodeWithText(QUESTION).assertDoesNotExist()
            assertNull(shadowOf(app).nextStartedActivity)

            tap("Send messages to another phone")
            waitFor(QUESTION)
            tap("Send")
            waitFor("When the file is there, tap “Choose the file” on it.")
            compose.waitForIdle()
            sharedFile()
            assertNull(shadowOf(app).nextStartedActivity)
            tap("Share again")
            sharedFile()
            tap("Done")
            compose.onNodeWithText("Send messages to another phone").assertIsDisplayed()
            it.onActivity { activity -> assertFalse(activity.isFinishing) }
        }
    }

    private fun open(link: Intent = this.link, state: Bundle? = null): ActivityController<MainActivity> {
        // Only the filter in the manifest leads there.
        val found = app.packageManager.queryIntentActivities(Intent(link).setPackage(app.packageName), 0).single().activityInfo.name
        return Robolectric.buildActivity(MainActivity::class.java, Intent(link).setClassName(app, found))
            .run { if (state == null) setup() else setup(state) }
    }

    @Test
    fun `the link opens the question, and going back leads to the camera`() {
        val controller = open()
        waitFor(QUESTION)
        // Turned.
        controller.recreate()
        waitFor(QUESTION)
        tap("Cancel")
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
        assertTrue(shadowOf(controller.get()).isTaskMovedToBack || controller.get().isFinishing)
        controller.close()

        // From the recent apps.
        open(Intent(link).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).run {
            compose.waitForIdle()
            compose.onNodeWithText("Keypad").assertIsDisplayed()
            compose.onNodeWithText(QUESTION).assertDoesNotExist()
            close()
        }
    }

    @Test
    fun `what another app puts into the intent is not taken for the saved state`() {
        val file = File(app.noBackupFilesDir, "identity")
        assertTrue(file.isFile)
        for (extras in listOf(Bundle().apply { putString("file", file.path) }, Bundle().apply { putString("link", link.dataString) }, Bundle().apply { putInt("link", 1) })) {
            val intent = Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java).putExtras(extras)
            Robolectric.buildActivity(MainActivity::class.java, intent).setup().run {
                compose.waitForIdle()
                compose.onNodeWithText("Keypad").assertIsDisplayed()
                compose.onNodeWithText("Send messages to another phone").assertDoesNotExist()
                compose.onNodeWithText(QUESTION).assertDoesNotExist()
                close()
            }
        }
    }

    @Test
    fun `a code that is gone with its screen holds nothing back, one that Android brings back does`() {
        fun expected() = runBlocking { container.phone.stateDao().get()!!.historyExpected }
        runBlocking { container.history.newCode() }
        Robolectric.buildActivity(MainActivity::class.java).setup(Bundle()).close()
        // The task of a camera app; the code may be on the screen in the app's own.
        Robolectric.buildActivity(MainActivity::class.java).run {
            shadowOf(get()).setIsTaskRoot(false)
            setup().close()
        }
        Thread.sleep(200)
        assertTrue(expected())
        Robolectric.buildActivity(MainActivity::class.java).setup().run {
            compose.waitUntil(5_000) { !expected() }
            close()
        }
    }

    @Test
    fun `a broken link and the phone's own code say so, and other links do not open the app`() {
        open(Intent(link).setData(Uri.parse("https://flarephone.app/pair"))).run {
            waitFor("That is not a Flarephone code.")
            close()
        }
        val own = PairingCode.ADDRESS + PairingCode(container.identity.contentKey!!).digits
        open(Intent(link).setData(Uri.parse(own))).run {
            waitFor("This is the code of this phone. Scan it with your other phone.")
            close()
        }
        for (other in listOf("http://flarephone.app/pair#1", "https://flarephone.app/", "https://flarephone.app/pair/1", "https://example.com/pair#1")) {
            val intent = Intent(link).setData(Uri.parse(other)).setPackage(app.packageName)
            assertEquals(other, 0, app.packageManager.queryIntentActivities(intent, 0).size)
        }
    }

    @Test
    fun `the question comes over what is open, and leaves it as it was`() {
        Robolectric.buildActivity(MainActivity::class.java).setup().run {
            tap("Messages")
            compose.onNodeWithContentDescription("New message").performClick()
            waitFor("Phone number. Separate several with commas.")
            // Twice.
            newIntent(link)
            newIntent(link)
            waitFor(QUESTION)
            tap("Send")
            waitFor("When the file is there, tap “Choose the file” on it.")
            // The new phone can open it.
            assertEquals(32, newPhone.open(sharedFile().copyOf(1_168), code.purpose).size)
            // The share window is not opened a second time.
            recreate()
            waitFor("When the file is there, tap “Choose the file” on it.")
            assertNull(shadowOf(app).nextStartedActivity)
            tap("Done")
            compose.onNodeWithText(QUESTION).assertDoesNotExist()
            waitFor("Phone number. Separate several with commas.")
            close()
        }
    }

    @Test
    fun `Android asks for the screen lock, also while the phone is turned`() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        val controller = open()
        waitFor(QUESTION)
        tap("Send")
        compose.waitForIdle()
        ShadowBiometricPrompt.authenticateCurrentSessionWithError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "")
        waitFor(QUESTION)
        tap("Send")
        compose.waitForIdle()
        controller.recreate()
        waitFor(QUESTION)
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        ShadowBiometricPrompt.authenticateCurrentSessionSuccessfully()
        waitFor("When the file is there, tap “Choose the file” on it.")
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(controller.get()).nextStartedActivity.action)
        controller.close()
    }

    /** It has nothing but the saved state then. */
    @Test
    fun `the question and the file are still there when Android has ended the process`() {
        fun restart(controller: ActivityController<MainActivity>): ActivityController<MainActivity> {
            val state = Bundle()
            controller.pause().stop().saveInstanceState(state).destroy()
            return open(state = state)
        }
        var controller = open()
        waitFor(QUESTION)
        controller = restart(controller)
        waitFor(QUESTION)
        tap("Send")
        waitFor("When the file is there, tap “Choose the file” on it.")
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(controller.get()).nextStartedActivity.action)
        controller = restart(controller)
        waitFor("When the file is there, tap “Choose the file” on it.")
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        tap("Done")
        controller = restart(controller)
        compose.waitForIdle()
        compose.onNodeWithText("Keypad").assertIsDisplayed()
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
        controller.close()
    }

    @Test
    fun `who has to sign in again is asked after it`() {
        container.identity.replace(container.identity.token.value!!, null)
        Robolectric.buildActivity(MainActivity::class.java).setup().run {
            waitFor("Sign in again to call and to receive texts.")
            newIntent(link)
            compose.waitUntilAtLeastOneExists(hasContentDescription("Sign in with Google"), 5_000)
            compose.onNodeWithText(QUESTION).assertDoesNotExist()
            get().onBackPressedDispatcher.onBackPressed()
            assertFalse(get().isFinishing)
            waitFor("Sign in again to call and to receive texts.")
            compose.onNodeWithText(QUESTION).assertDoesNotExist()

            newIntent(link)
            compose.waitUntilAtLeastOneExists(hasContentDescription("Sign in with Google"), 5_000)
            recreate()
            compose.onNodeWithContentDescription("Sign in with Google").performClick()
            waitFor(QUESTION)
            close()
        }
    }

    @Test
    fun `a call goes on behind the question`() {
        Robolectric.buildActivity(MainActivity::class.java).setup().run {
            (container.backend as FakeBackendApi).simulateIncomingCall()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                container.callManager.active?.state?.value?.phase == CallPhase.RINGING
            }
            newIntent(link)
            waitFor(QUESTION)
            tap("Send")
            waitFor("When the file is there, tap “Choose the file” on it.")
            assertEquals(CallPhase.RINGING, container.callManager.active?.state?.value?.phase)
            container.callManager.active?.hangup()
            close()
        }
    }
}
