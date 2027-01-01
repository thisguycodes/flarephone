package codes.thisguy.apps.flarephone.data

import codes.thisguy.apps.flarephone.backend.BackendJson
import java.security.GeneralSecurityException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCipherTest {
    private val key = ByteArray(32) { it.toByte() }
    private val cipher = BackupCipher(key)
    private val month = "8adc89f941958303.0b8f6c1e-6a5d-4a52-9d0e-6f1f4f3b2a10.2026-12"

    /** Made with Python's cryptography library: the format must not change unnoticed. */
    @Test
    fun `the shared example opens`() {
        assertEquals(month, cipher.monthName("0b8f6c1e-6a5d-4a52-9d0e-6f1f4f3b2a10", "2026-12"))
        val json = cipher.open(month, SEALED_MONTH.hexToByteArray())
        assertEquals("0b794e197efcb29357de80cea3589090d5e16280950625896648dc2bd3ca947e", cipher.mac(month, json))
        val message = BackendJson.decodeFromString<BackedUpMonth>(json.decodeToString()).messages.single()
        assertEquals("Hello from ThisGuy" to true, message.message.text to message.read)

        assertEquals("picture", cipher.open("8adc89f941958303.file.m1.0", SEALED_PICTURE.hexToByteArray()).decodeToString())
    }

    @Test
    fun `what was sealed opens under its name and key only`() {
        val content = ByteArray(5_000) { 7 }
        for (name in listOf(month, cipher.pictureName("m1", 0))) {
            val sealed = cipher.seal(name, content)
            assertArrayEquals(content, cipher.open(name, sealed))
            assertFalse(sealed.contentEquals(cipher.seal(name, content)))
            assertThrows(GeneralSecurityException::class.java) { cipher.open(name + "1", sealed) }
            assertThrows(GeneralSecurityException::class.java) { BackupCipher(ByteArray(32)).open(name, sealed) }
            assertThrows(GeneralSecurityException::class.java) { cipher.open(name, sealed.copyOf(10)) }
            assertThrows(GeneralSecurityException::class.java) { cipher.open(name, sealed.also { it[0] = 2 }) }
        }
        // Only text is worth compressing.
        assertTrue(cipher.seal(month, content).size < 200)
        assertEquals(5_000 + 1 + 12 + 16, cipher.seal(cipher.pictureName("m1", 0), content).size)
    }

    @Test
    fun `names tell the key, the kind and the device`() {
        assertEquals("d1", cipher.deviceOfKeys(cipher.keysName("d1")))
        assertNull(cipher.deviceOfKeys(month))
        assertNull(cipher.deviceOfKeys(BackupCipher(ByteArray(32)).keysName("d1")))
        assertTrue(cipher.isMonth(month))
        assertFalse(cipher.isMonth(cipher.keysName("d1")) || cipher.isMonth(cipher.pictureName("m1", 0)))
        val older = cipher.olderKeyName(BackupCipher(ByteArray(32)))
        assertEquals(BackupCipher(ByteArray(32)).id, cipher.idOfOlderKey(older))
        assertTrue(cipher.owns(older))
        assertFalse(BackupCipher(ByteArray(32)).run { owns(older) || idOfOlderKey(older) != null })
        assertNull(cipher.idOfOlderKey(month))
        assertFalse(cipher.isMonth(older))
        assertNull(cipher.deviceOfKeys(older))
        assertNotEquals(cipher.mac("a", ByteArray(1)), cipher.mac("b", ByteArray(1)))
    }

    private companion object {
        const val SEALED_MONTH =
            "01000102030405060708090a0b7dac7662e9ca8fe9605412ab71dc5e4effd969343b2e75b91d76e4cb5dbec9875899d4315eedcc2edd5bb45b4e" +
                "74015fb32b865d90f688cd0455e80dfa8393bbfed9c70c04c19004cce8734e0e2271647f5dc735d43c7448605e41ed9c8d6755c4f4351f7e" +
                "489e00c5d777af09540930d8ac85d9d551b8d04b9456ba4080be83a9d7ebca7c46c0df2fa81d4d78d897e2f283700a260b1b897e55aa7dc4" +
                "79bf5201c14c2dd57e010078f14e5b30b6e3cdce2246a2f55b4df71365e752231a07ac990db66c40122fda45f8eeef6ff51b3644"
        const val SEALED_PICTURE = "01000102030405060708090a0b124e1d169cb8eaa62b75f038d6837624005593e7af2c53"
    }
}
