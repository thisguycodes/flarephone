package codes.thisguy.apps.flarephone.ui.pair

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.data.PairingCode
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.Decoder
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // draws the logo
class QArtTest {
    private val navy = Color.rgb(0x10, 0x1A, 0x2F)
    private val digits = List(20) { PairingCode(Base64.getEncoder().encodeToString(ByteArray(1_216) { i -> (i * it).toByte() })).digits }

    private fun picture(digits: String) = codePicture(RuntimeEnvironment.getApplication(), PairingCode.ADDRESS, digits)

    /** Enlarged as on the screen, in its colours. */
    private fun read(picture: Bitmap): String {
        val large = Bitmap.createScaledBitmap(picture, picture.width * 4, picture.height * 4, false)
        val pixels = IntArray(large.width * large.height).also { large.getPixels(it, 0, large.width, 0, 0, large.width, large.height) }
        val source = RGBLuminanceSource(large.width, large.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    @Test
    fun `the code is read back, without a single error to correct`() {
        for (digits in digits) {
            val picture = picture(digits)
            assertEquals(65 to 65, picture.width to picture.height)
            val modules = BitMatrix(57)
            for (y in 0 until 57) for (x in 0 until 57) if (picture.getPixel(x + 4, y + 4) == navy) modules.set(x, y)
            val exact = Decoder().decode(modules)
            assertEquals(0, exact.errorsCorrected)
            assertTrue(exact.text, exact.text.startsWith(PairingCode.ADDRESS + digits))
            assertTrue(exact.text, exact.text.matches(Regex(".{106}[0-9]{501}")))
            assertNotNull(PairingCode.parse(exact.text))
            assertEquals(exact.text, read(picture))
        }
    }

    @Test
    fun `the logo is light, what is around it dark, and the border closed`() {
        val picture = picture(digits[0])
        fun navyAt(x: Int, y: Int) = picture.getPixel(x + 4, y + 4) == navy
        val drawn = Bitmap.createBitmap(57, 57, Bitmap.Config.ARGB_8888)
        RuntimeEnvironment.getApplication().getDrawable(R.drawable.ic_launcher_foreground)!!.run {
            setBounds(-14, -18, 78, 74)
            draw(Canvas(drawn))
        }
        val (logo, rest) = (0 until 57 * 57).map { it % 57 to it / 57 }.partition { (x, y) -> Color.alpha(drawn.getPixel(x, y)) > 127 }
        val around = rest.filter { (x, y) -> logo.any { (a, b) -> (a - x) * (a - x) + (b - y) * (b - y) <= 9 } }
        // What is left are finders, check bytes and the fixed text, which cannot be chosen.
        assertTrue(logo.count { (x, y) -> !navyAt(x, y) } > logo.size * .85)
        assertTrue(around.count { (x, y) -> navyAt(x, y) } > around.size * .8)

        for (i in 0 until 65) for (edge in listOf(0, 3, 61, 64)) {
            assertTrue(picture.getPixel(i, edge) != navy && picture.getPixel(edge, i) != navy)
        }
        // The gradient goes over the whole picture.
        assertEquals(Color.rgb(0xFF, 0xC9, 0x3F), picture.getPixel(64, 0))
        assertEquals(Color.rgb(0xF4, 0x51, 0x2F), picture.getPixel(0, 64))
    }
}
