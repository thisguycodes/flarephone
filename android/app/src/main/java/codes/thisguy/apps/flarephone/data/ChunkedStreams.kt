package codes.thisguy.apps.flarephone.data

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * AES-GCM for more than fits into memory: in chunks, each with its own tag. The nonce counts them and marks the last, so
 * that none can be changed, moved or left out. This is the STREAM construction (https://eprint.iacr.org/2015/189).
 */

private const val CHUNK = 64 * 1024
private const val TAG = 16

/** One direction of one stream. A [key] is for one stream only, because the nonces start from 0. */
private class Chunks(private val mode: Int, key: ByteArray) {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val key = SecretKeySpec(key, "AES")
    private var count = 0L

    fun next(content: ByteArray, size: Int, last: Boolean): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(if (last) 1 else 0).putLong(count++).array()
        cipher.init(mode, key, GCMParameterSpec(TAG * 8, nonce))
        return cipher.doFinal(content, 0, size)
    }
}

/** Encrypts it into [file], and returns the new key, base64. The file is then safely on the disk. */
fun InputStream.encryptTo(file: File): String {
    val key = ByteArray(32).also(SecureRandom()::nextBytes)
    file.outputStream().use { out ->
        val encrypted = EncryptingStream(out, key)
        copyTo(encrypted)
        encrypted.finish()
        out.fd.sync()
    }
    return Base64.getEncoder().encodeToString(key)
}

/** The content of a file that [encryptTo] has made. Reading throws [IOException] if it is damaged. */
fun File.decrypt(key: String): InputStream = DecryptingStream(inputStream(), Base64.getDecoder().decode(key))

/** How long the content of a file with [length] bytes is. */
fun decryptedLength(length: Long): Long = length - TAG * Math.ceilDiv(length, (CHUNK + TAG).toLong())

class EncryptingStream(private val out: OutputStream, key: ByteArray) : OutputStream() {
    private val chunks = Chunks(Cipher.ENCRYPT_MODE, key)
    private val chunk = ByteArray(CHUNK)
    private var filled = 0

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            if (filled == CHUNK) writeChunk(last = false)
            val size = minOf(length - done, CHUNK - filled)
            bytes.copyInto(chunk, filled, offset + done, offset + done + size)
            filled += size
            done += size
        }
    }

    /** Without this end nothing counts as complete. Not part of close(), which also follows a failure. */
    fun finish() = writeChunk(last = true)

    private fun writeChunk(last: Boolean) {
        out.write(chunks.next(chunk, filled, last))
        filled = 0
    }
}

/** Gives out only what is authentic. Throws [IOException] if [source] was changed or is cut short. */
class DecryptingStream(source: InputStream, key: ByteArray) : InputStream() {
    private val source = PushbackInputStream(source)
    private val chunks = Chunks(Cipher.DECRYPT_MODE, key)
    private var chunk = ByteArray(0)
    private var position = 0
    private var last = false

    override fun close() = source.close()

    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xFF
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (position == chunk.size) {
            if (last) return -1
            readChunk()
        }
        val size = minOf(length, chunk.size - position)
        chunk.copyInto(bytes, offset, position, position + size)
        position += size
        return size
    }

    private fun readChunk() {
        val sealed = source.readNBytes(CHUNK + TAG)
        val next = source.read()
        if (next == -1) last = true else source.unread(next)
        chunk = try {
            chunks.next(sealed, sealed.size, last)
        } catch (e: GeneralSecurityException) {
            throw IOException(e)
        }
        position = 0
    }
}
