package codes.thisguy.apps.flarephone

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager.LayoutParams
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import codes.thisguy.apps.flarephone.backend.DriveFile
import codes.thisguy.apps.flarephone.backend.GoogleAccount
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.PasskeyTask
import codes.thisguy.apps.flarephone.push.installInertWorkManager
import codes.thisguy.apps.flarephone.ui.MainActivity
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The two sides on the screen, each with a second phone played by the test or by the mock. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairingTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = RuntimeEnvironment.getApplication() as PhoneApplication
    private val container = app.container

    @Before
    fun signIn() = runBlocking {
        installInertWorkManager(app)
        container.session.login(GoogleAccount.idToken(app)) {}
        container.backupPasskey.protect(app)
        assertTrue(container.restore.run())
    }

    private fun pairFile(): DriveFile? = runBlocking { container.drive.list().singleOrNull { PairingCode.isFile(it.name) } }
    private fun content(file: DriveFile) = runBlocking { container.drive.read(file.id) }

    private fun waitFor(text: String) = compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)

    private fun openSettings(row: String) {
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText(row).performScrollTo().performClick()
    }

    private fun read(picture: Bitmap): String {
        val pixels = IntArray(picture.width * picture.height)
        picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
        val source = RGBLuminanceSource(picture.width, picture.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    @Test
    fun `the code on the screen brings the key, and protects itself while it is there`(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun window() = LayoutParams().also { copy -> scenario.onActivity { copy.copyFrom(it.window.attributes) } }
            openSettings("Get messages from another phone")
            compose.waitUntilAtLeastOneExists(hasContentDescription("Code for your other phone"), 10_000)
            val flags = LayoutParams.FLAG_SECURE or LayoutParams.FLAG_KEEP_SCREEN_ON
            assertEquals(flags to LayoutParams.BRIGHTNESS_OVERRIDE_FULL, window().let { (it.flags and flags) to it.screenBrightness })

            val link = read(compose.onNodeWithContentDescription("Code for your other phone").performScrollTo().captureToImage().asAndroidBitmap())
            val code = PairingCode.parse(link)!!
            val file = pairFile()!!
            assertEquals(code.fileName, file.name)
            val key = ByteArray(32) { it.toByte() }
            val reply = Sealing.seal(Base64.getEncoder().encodeToString(content(file)), key, code.purpose)
            container.drive.write(file.id, file.name, mac = "", reply)

            waitFor("This phone now has the key.")
            assertArrayEquals(key, container.identity.backupKey)
            assertEquals(0 to LayoutParams.BRIGHTNESS_OVERRIDE_NONE, window().let { (it.flags and flags) to it.screenBrightness })
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Set up another phone").assertExists()
        }
    }

    @Test
    fun `leaving the screen deletes the file`() {
        ActivityScenario.launch<MainActivity>(AppIntents.getKey(app)).use {
            compose.waitUntilAtLeastOneExists(hasContentDescription("Code for your other phone"), 10_000)
            assertTrue(pairFile() != null)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntil(10_000) { pairFile() == null }
        }
    }

    /** As after starting over: the old backup and its passkey are still there. */
    @Test
    fun `the notice of another backup leads to its passkey, too`() {
        val old = container.identity.backupKey!!
        runBlocking { container.backupPasskey.protect(app, PasskeyTask.START_OVER) }
        // Before the two are joined, as on a phone that has never had the old key.
        runBlocking { container.drive.list().filter { it.name.endsWith(".older") }.forEach { container.drive.delete(it.id) } }
        ActivityScenario.launch<MainActivity>(AppIntents.getKey(app)).use {
            val button = hasText("Use a passkey instead")
            compose.waitUntilAtLeastOneExists(button, 5_000)
            compose.onNode(button).performScrollTo().performClick()
            compose.waitUntil(5_000) { container.identity.backupKey.contentEquals(old) }
            compose.waitUntilDoesNotExist(button, 5_000)
        }
    }

    @Test
    fun `a scanned code is asked about, then the key is sent`() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openSettings("Set up another phone")
            waitFor("Send the backup key?")
            val file = pairFile()!!
            val publicKey = content(file)
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Send the backup key?").assertDoesNotExist()
            assertArrayEquals(publicKey, content(file))

            compose.onNodeWithText("Set up another phone").performClick()
            waitFor("Send the backup key?")
            compose.onNodeWithText("Send").performClick()
            waitFor("Key sent.")
        }
    }

    @Test
    fun `a link from another app opens the same question`(): Unit = runBlocking {
        val pair = SealingKey.generate()
        val publicKey = Base64.getDecoder().decode(pair.publicKey)
        val code = PairingCode(publicKey)
        val id = container.drive.write(null, code.fileName, mac = "", publicKey)
        val link = Intent(Intent.ACTION_VIEW, Uri.parse(PairingCode.ADDRESS + code.digits + "000")).addCategory(Intent.CATEGORY_BROWSABLE)
        // The filter in the manifest takes it.
        val found = app.packageManager.queryIntentActivities(link.setPackage(app.packageName), 0).single().activityInfo.name
        ActivityScenario.launch<MainActivity>(link.setClassName(app, found)).use {
            waitFor("Send the backup key?")
            assertArrayEquals(publicKey, container.drive.read(id))
            compose.onNodeWithText("Send").performClick()
            waitFor("Key sent.")
            val reply = container.drive.read(id)
            assertNotEquals(publicKey.size, reply.size)
            assertArrayEquals(container.identity.backupKey, pair.open(reply, code.purpose))
            compose.onNodeWithText("OK").performClick()
            compose.onNodeWithText("Key sent.", substring = true).assertDoesNotExist()
        }
    }
}
