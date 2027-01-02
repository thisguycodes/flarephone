package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.data.Attachment
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.serialization.Serializable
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
        val privateKey: String, val publicKey: String, val keyId: String, val entry: Sealed, val content: Sealed,
    )

    // Made by the backend's library, so it proves that both sides use the same format.
    private val vector = BackendJson.decodeFromString<Vector>(File("../../docs/sealing-vector.json").readText())
    private val key = SealingKey(vector.privateKey, vector.publicKey)
    private val messageId = "0b8f6c1e-6a5d-4a52-9d0e-6f1f4f3b2a10"

    private fun bytes(base64: String): ByteArray = Base64.getDecoder().decode(base64)

    private fun assertRefused(sealed: ByteArray, purpose: String, key: SealingKey = this.key, aad: String = "") {
        assertThrows(GeneralSecurityException::class.java) { key.open(sealed, purpose, aad) }
    }

    @Test
    fun `the shared vector opens`() {
        assertEquals(vector.keyId, key.id)
        assertEquals("" to messageId, vector.entry.aad to vector.content.aad)

        val entry = key.open(bytes(vector.entry.sealed), Sealing.ENTRY).decodeToString()
        assertEquals(
            QueueItem.NewMessage(
                Message(
                    id = messageId, lineId = "line-1", direction = MessageDirection.INBOUND, from = "+12025550123",
                    participants = listOf("+12025550123"), files = 1,
                    status = MessageStatus.RECEIVED, sentAt = 1798700000000, attempt = 1,
                ),
            ),
            BackendJson.decodeFromString<QueueItem>(entry),
        )
        val fileKey = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        assertEquals(
            MessageContent("Hello ThisGuy, árvíztűrő 👋", listOf(Attachment("image/png", "sunset.png", fileKey))),
            key.open<MessageContent>(vector.content.sealed, Sealing.CONTENT, vector.content.aad),
        )
    }

    @Test
    fun `another key, purpose or message and damaged bytes are refused`() {
        val entry = bytes(vector.entry.sealed)
        assertRefused(entry, Sealing.ENTRY, key = SealingKey.generate())
        assertRefused(entry, Sealing.CONTENT)
        assertRefused(bytes(vector.content.sealed), Sealing.ENTRY, aad = messageId)
        assertRefused(bytes(vector.content.sealed), Sealing.CONTENT, aad = "another message")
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
