package codes.thisguy.apps.flarephone.backend

import android.app.PendingIntent
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Two files can have the same [name]. */
@Serializable
data class DriveFile(
    val id: String,
    val name: String,
    /** RFC 3339 in UTC, so that the text sorts by time. */
    val modifiedTime: String,
    private val appProperties: Map<String, String> = emptyMap(),
) {
    /** What [DriveFiles.write] was given. */
    val mac: String? get() = appProperties["mac"]

    companion object {
        fun of(id: String, name: String, modifiedTime: String, mac: String?) =
            DriveFile(id, name, modifiedTime, if (mac == null) emptyMap() else mapOf("mac" to mac))
    }
}

/**
 * The app's hidden folder in the Google Drive of the signed-in user. Every function throws
 * [IOException], and [DriveNotAllowedException] if the user has to allow the access (again).
 */
interface DriveFiles {
    /** Null if the app may use the Drive of the user [email]; otherwise Google's question to the user. */
    suspend fun permission(email: String): PendingIntent?
    suspend fun list(): List<DriveFile>
    suspend fun read(id: String): ByteArray

    /** Replaces the file [id], or creates one. Returns its id. */
    suspend fun write(id: String?, name: String, mac: String, content: ByteArray): String

    /** For good, without a bin. */
    suspend fun delete(id: String)
}

class DriveNotAllowedException : IOException("the user has not allowed Google Drive")

/** Access tokens for the Drive of the signed-in user. Throws like [DriveFiles]. */
interface DriveAccess {
    suspend fun permission(email: String): PendingIntent?
    suspend fun token(): String

    /** Drive has refused [token]: the next one must be new. */
    suspend fun forget(token: String)
}

/** [DriveFiles] over the Drive API, version 3. Its client is not the one that adds our own token. */
class HttpDriveFiles(private val access: DriveAccess, baseUrl: String = "https://www.googleapis.com/") : DriveFiles {
    @Serializable
    private class FileList(val files: List<DriveFile>, val nextPageToken: String? = null)

    @Serializable
    private class Metadata(val name: String, val appProperties: Map<String, String>, val parents: List<String>?)

    @Serializable
    private class Written(val id: String)

    private class Reply(val body: ByteArray, val location: HttpUrl?)

    private val base = baseUrl.toHttpUrl()
    private val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun permission(email: String): PendingIntent? = access.permission(email)

    override suspend fun list(): List<DriveFile> {
        val files = mutableListOf<DriveFile>()
        var page: String? = null
        do {
            val url = url("drive/v3/files") {
                addQueryParameter("spaces", FOLDER)
                addQueryParameter("fields", "nextPageToken,files(id,name,modifiedTime,appProperties)")
                addQueryParameter("pageSize", "1000")
                page?.let { addQueryParameter("pageToken", it) }
            }
            val list = authorized(Request.Builder().url(url)).json<FileList>()
            files += list.files
            page = list.nextPageToken
        } while (page != null)
        return files
    }

    override suspend fun read(id: String): ByteArray =
        authorized(Request.Builder().url(url("drive/v3/files/$id") { addQueryParameter("alt", "media") })).body

    /** Drive's resumable upload, the one kind that is made for every size. */
    override suspend fun write(id: String?, name: String, mac: String, content: ByteArray): String {
        val url = url("upload/drive/v3/files" + if (id == null) "" else "/$id") { addQueryParameter("uploadType", "resumable") }
        // A file cannot be given a parent again.
        val metadata = Metadata(name, mapOf("mac" to mac), if (id == null) listOf(FOLDER) else null)
        val body = BackendJson.encodeToString(metadata).toRequestBody("application/json; charset=utf-8".toMediaType())
        val upload = authorized(Request.Builder().url(url).method(if (id == null) "POST" else "PATCH", body)).location
            ?: throw IOException("no address for the upload")
        // The address itself is the permission.
        val reply = send(Request.Builder().url(upload).put(content.toRequestBody("application/octet-stream".toMediaType())).build())
            ?: throw IOException("the upload was refused")
        return reply.json<Written>().id
    }

    override suspend fun delete(id: String) {
        authorized(Request.Builder().url(url("drive/v3/files/$id") {}).delete())
    }

    private inline fun <reified T> Reply.json(): T = try {
        BackendJson.decodeFromString<T>(body.decodeToString())
    } catch (e: SerializationException) {
        throw IOException("unexpected reply", e)
    }

    private fun url(path: String, change: HttpUrl.Builder.() -> Unit) = base.newBuilder().addPathSegments(path).apply(change).build()

    /** A cached token can be dead before its time. */
    private suspend fun authorized(request: Request.Builder): Reply {
        fun with(token: String) = request.header("Authorization", "Bearer $token").build()
        val token = access.token()
        send(with(token))?.let { return it }
        access.forget(token)
        return send(with(access.token())) ?: throw IOException("Drive refuses a new token")
    }

    /** Null after a 401. */
    private suspend fun send(request: Request): Reply? = runInterruptible(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> Reply(response.body.bytes(), response.header("Location")?.let(response.request.url::resolve))
                response.code == 401 -> null
                else -> throw IOException("Drive answered ${response.code} to a ${request.method}")
            }
        }
    }

    private companion object {
        const val FOLDER = "appDataFolder"
    }
}
