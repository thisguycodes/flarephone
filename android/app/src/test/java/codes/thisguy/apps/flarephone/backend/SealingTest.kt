package codes.thisguy.apps.flarephone.backend

import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.serialization.Serializable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SealingTest {
    @Serializable
    class Sealed(val info: String, val aad: String, val plaintext: String, val sealed: String)

    @Serializable
    class Vector(
        val privateKey: String, val publicKey: String, val keyId: String, val entry: Sealed, val call: Sealed, val file: Sealed,
    )

    // Made by the backend's library, so it proves that both sides use the same format.
    private val vector = BackendJson.decodeFromString<Vector>(File("../../docs/sealing-vector.json").readText())
    private val key = SealingKey(vector.privateKey, vector.publicKey)
    private val messageId = "0b8f6c1e-6a5d-4a52-9d0e-6f1f4f3b2a10"

    private fun bytes(base64: String): ByteArray = Base64.getDecoder().decode(base64)

    private fun assertRefused(sealed: ByteArray, purpose: String, context: String = "", key: SealingKey = this.key) {
        assertThrows(GeneralSecurityException::class.java) { key.open(sealed, purpose, context) }
    }

    @Test
    fun `the shared vector opens`() {
        assertEquals(vector.keyId, key.id)

        val entry = key.open(bytes(vector.entry.sealed), Sealing.ENTRY).decodeToString()
        assertEquals(
            QueueItem.NewMessage(
                Message(
                    id = messageId, lineId = "line-1", direction = MessageDirection.INBOUND, from = "+12025550123",
                    participants = listOf("+12025550123"), text = "Hello ThisGuy, árvíztűrő 👋",
                    media = listOf(MediaRef(contentType = "image/png", fileName = "sunset.png")),
                    status = MessageStatus.RECEIVED, sentAt = 1798700000000, attempt = 1,
                ),
            ),
            BackendJson.decodeFromString<QueueItem>(entry),
        )
        val call = key.open(bytes(vector.call.sealed), Sealing.CALL).decodeToString()
        assertEquals(
            CallAlert("c_01JFD3", "line-1", "+12025550123", last = 1798700000123), BackendJson.decodeFromString<CallAlert>(call),
        )
        val file = key.open(bytes(vector.file.sealed), Sealing.FILE, Sealing.fileContext(messageId, 0))
        assertArrayEquals(bytes(vector.file.plaintext), file)
    }

    @Test
    fun `another key, purpose or place and damaged bytes are refused`() {
        val entry = bytes(vector.entry.sealed)
        assertRefused(entry, Sealing.ENTRY, key = SealingKey.generate())
        assertRefused(entry, Sealing.CALL)
        assertRefused(bytes(vector.file.sealed), Sealing.FILE, Sealing.fileContext(messageId, 1))
        for (position in listOf(0, 1_100, 1_120, entry.lastIndex)) {
            val changed = entry.clone().also { it[position] = (it[position] + 1).toByte() }
            assertRefused(changed, Sealing.ENTRY)
        }
        assertRefused(entry.copyOf(1_135), Sealing.ENTRY)
        assertRefused(ByteArray(0), Sealing.ENTRY)
    }

    @Test
    fun `a new key opens what is sealed for it, also after it was saved`() {
        val fresh = SealingKey.generate()
        assertEquals(1_216, bytes(fresh.publicKey).size)
        val saved = BackendJson.decodeFromString<SealingKey>(BackendJson.encodeToString(fresh))
        val sealed = Sealing.seal(fresh.publicKey, "hi".toByteArray(), Sealing.ENTRY)
        assertEquals(1_136 + 2, sealed.size)
        assertEquals("hi", saved.open(sealed, Sealing.ENTRY).decodeToString())
        assertEquals(fresh.id, saved.id)
    }
}
