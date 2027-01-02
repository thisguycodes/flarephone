package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.backend.Sealing
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PairingCodeTest {
    @Test
    fun `the link has one form`() {
        val code = PairingCode(KEY)
        assertEquals(78, code.digits.length)
        val link = PairingCode.ADDRESS + code.digits
        for (good in listOf(link, link + "0", link + "9".repeat(501))) {
            val parsed = PairingCode.parse(good)!!
            assertEquals(code.digits to code.purpose, parsed.digits to parsed.purpose)
        }
        // Leading zeros count.
        val zeros = PairingCode.parse(PairingCode.ADDRESS + "0".repeat(77) + "1")!!
        assertEquals("flarephone/history/1/" + "0".repeat(31) + "1", zeros.purpose)
        assertEquals("0".repeat(77) + "1", zeros.digits)

        val largest = (1.toBigInteger().shiftLeft(256) - 1.toBigInteger()).toString()
        assertNotNull(PairingCode.parse(PairingCode.ADDRESS + largest))
        val tooLarge = 1.toBigInteger().shiftLeft(256).toString()
        for (bad in listOf(
            "", "https://example.com", link.replace("https", "http"), link.replace(".app", ".example"), link.replace("/pair", "/pairs"), " $link", "$link\n",
            link.dropLast(1), link + "a", link.dropLast(1) + "٣", PairingCode.ADDRESS + tooLarge, link.replace("#", "?"),
        )) {
            assertNull(bad, PairingCode.parse(bad))
        }
    }

    @Test
    fun `it belongs to one public key, and each has its own secret`() {
        val code = PairingCode.parse(PairingCode.ADDRESS + PairingCode(KEY).digits)!!
        assertTrue(code.isFor(KEY))
        assertEquals(Sealing.keyId(KEY), code.keyId)
        assertFalse(code.isFor(KEY.replaceFirst('A', 'B')))
        assertTrue(code.purpose != PairingCode(KEY).purpose)
    }

    private companion object {
        val KEY: String = Base64.getEncoder().encodeToString(ByteArray(1_216))
    }
}
