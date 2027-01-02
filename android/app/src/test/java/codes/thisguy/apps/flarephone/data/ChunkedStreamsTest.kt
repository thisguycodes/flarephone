package codes.thisguy.apps.flarephone.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private const val CHUNK = 65_536
private const val SEALED_CHUNK = CHUNK + 16

class ChunkedStreamsTest {
    private val key = ByteArray(32) { 7 }

    private fun encrypt(content: ByteArray) = ByteArrayOutputStream().also { out ->
        EncryptingStream(out, key).apply {
            content.toList().chunked(50_001).forEach { write(it.toByteArray()) }
            finish()
        }
    }.toByteArray()

    private fun decrypt(sealed: ByteArray) = DecryptingStream(sealed.inputStream(), key).readBytes()

    @Test
    fun `every length comes back`() {
        for (size in listOf(0, 1, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK, 200_000)) {
            val content = Random(size).nextBytes(size)
            assertArrayEquals(content, decrypt(encrypt(content)))
        }
    }

    @Test
    fun `nothing can be changed, moved, left out, added or cut off`() {
        val sealed = encrypt(Random(1).nextBytes(3 * CHUNK))
        val (one, two, three) = sealed.toList().chunked(SEALED_CHUNK).map { it.toByteArray() }
        val broken = listOf(
            two + one + three, one + three, one + two, one, ByteArray(0), sealed.copyOf(10), sealed.copyOf(sealed.size - 1),
            sealed + 0, sealed + three, one + one + three,
        ) + listOf(0, CHUNK, SEALED_CHUNK, sealed.size - 1).map { sealed.copyOf().apply { this[it] = (this[it] + 1).toByte() } }
        for (file in broken) assertThrows(IOException::class.java) { decrypt(file) }
        assertThrows(IOException::class.java) { DecryptingStream(sealed.inputStream(), ByteArray(32)).read() }
    }

    @Test
    fun `without its end nothing counts as complete`() {
        val out = ByteArrayOutputStream()
        EncryptingStream(out, key).apply { write(ByteArray(2 * CHUNK + 1)) }.close()
        assertThrows(IOException::class.java) { decrypt(out.toByteArray()) }
    }
}
