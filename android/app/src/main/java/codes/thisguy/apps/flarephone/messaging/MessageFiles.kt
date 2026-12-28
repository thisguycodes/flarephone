package codes.thisguy.apps.flarephone.messaging

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import codes.thisguy.apps.flarephone.data.OutgoingAttachment
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** On-disk layout of message media: `filesDir/outgoing` (picked, not yet sent) and `filesDir/media` (downloads). */
internal object MessageFiles {
    private const val OUTGOING_DIR = "outgoing"
    private const val MEDIA_DIR = "media"

    /** Copies a picked attachment (file path or content:// URI) into app storage so it survives until sent. */
    fun copyOutgoing(context: Context, attachment: OutgoingAttachment): File {
        val dir = File(context.filesDir, OUTGOING_DIR).apply { mkdirs() }
        val target = File(dir, UUID.randomUUID().toString() + extensionSuffix(attachment.contentType, attachment.fileName))
        val input = if (attachment.localPath.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(attachment.localPath))
                ?: throw FileNotFoundException(attachment.localPath)
        } else {
            File(attachment.localPath).inputStream()
        }
        try {
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        return target
    }

    fun mediaFile(context: Context, mediaId: String, contentType: String): File {
        val dir = File(context.filesDir, MEDIA_DIR).apply { mkdirs() }
        val safeId = mediaId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, safeId + extensionSuffix(contentType, null))
    }

    fun deleteAll(context: Context) {
        File(context.filesDir, OUTGOING_DIR).deleteRecursively()
        File(context.filesDir, MEDIA_DIR).deleteRecursively()
    }

    private fun extensionSuffix(contentType: String, fileName: String?): String {
        val fromName = fileName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && it.length <= 5 }
        val mime = contentType.substringBefore(';').trim().lowercase()
        val extension = fromName
            ?: MimeTypeMap.getSingleton()?.getExtensionFromMimeType(mime)
            ?: mime.substringAfter('/', "").substringBefore('+')
        val safe = extension.filter { it.isLetterOrDigit() }
        return if (safe.isEmpty()) "" else ".$safe"
    }
}
