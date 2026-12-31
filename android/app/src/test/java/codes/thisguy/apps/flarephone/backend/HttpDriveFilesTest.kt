package codes.thisguy.apps.flarephone.backend

import android.app.PendingIntent
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class HttpDriveFilesTest {
    private val server = MockWebServer()
    private val forgotten = mutableListOf<String>()
    private val access = object : DriveAccess {
        override suspend fun permission(email: String): PendingIntent? = null
        override suspend fun token() = "token-${forgotten.size + 1}"
        override suspend fun forget(token: String) {
            forgotten += token
        }
    }
    private lateinit var drive: DriveFiles

    @Before
    fun setUp() {
        server.start()
        drive = HttpDriveFiles(access, server.url("/").toString())
    }

    @After
    fun tearDown() = server.close()

    private fun reply(body: String = "", code: Int = 200, vararg headers: Pair<String, String>) =
        server.enqueue(MockResponse.Builder().code(code).body(body).apply { headers.forEach { addHeader(it.first, it.second) } }.build())

    private fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request arrived")

    @Test
    fun `every page of the hidden folder is listed`() = runBlocking {
        reply("""{"nextPageToken":"next","files":[{"id":"1","name":"a","modifiedTime":"t1","appProperties":{"mac":"m"}}]}""")
        reply("""{"files":[{"id":"2","name":"b","modifiedTime":"t2"}]}""")
        assertEquals(listOf(DriveFile.of("1", "a", "t1", "m"), DriveFile.of("2", "b", "t2", null)), drive.list())

        val first = take()
        assertEquals("/drive/v3/files", first.url.encodedPath)
        assertEquals("appDataFolder", first.url.queryParameter("spaces"))
        assertEquals("nextPageToken,files(id,name,modifiedTime,appProperties)", first.url.queryParameter("fields"))
        assertNull(first.url.queryParameter("pageToken"))
        assertEquals("Bearer token-1", first.headers["Authorization"])
        assertEquals("next", take().url.queryParameter("pageToken"))
    }

    @Test
    fun `a file is read`() = runBlocking {
        reply("content")
        assertEquals("content", drive.read("id1").decodeToString())
        assertEquals("/drive/v3/files/id1?alt=media", take().target)
    }

    @Test
    fun `a new file is created in the folder, a known one replaced`() = runBlocking {
        for (id in listOf(null, "id1")) {
            reply(headers = arrayOf("Location" to server.url("/session?upload_id=7").toString()))
            reply("""{"kind":"drive#file","id":"id1","name":"a"}""")
            assertEquals("id1", drive.write(id, "a", "m", "content".toByteArray()))

            val start = take()
            val metadata = start.body?.utf8()
            if (id == null) {
                assertEquals("POST /upload/drive/v3/files?uploadType=resumable", "${start.method} ${start.target}")
                assertEquals("""{"name":"a","appProperties":{"mac":"m"},"parents":["appDataFolder"]}""", metadata)
            } else {
                assertEquals("PATCH /upload/drive/v3/files/id1?uploadType=resumable", "${start.method} ${start.target}")
                assertEquals("""{"name":"a","appProperties":{"mac":"m"}}""", metadata)
            }
            val upload = take()
            assertEquals("PUT /session?upload_id=7", "${upload.method} ${upload.target}")
            assertEquals("content", upload.body?.utf8())
            assertNull(upload.headers["Authorization"])
        }
    }

    @Test
    fun `a file is deleted`() = runBlocking {
        reply(code = 204)
        drive.delete("id1")
        assertEquals("DELETE /drive/v3/files/id1", take().run { "$method $target" })
    }

    @Test
    fun `a dead token is replaced once`() = runBlocking {
        reply(code = 401)
        reply("content")
        assertEquals("content", drive.read("id1").decodeToString())
        assertEquals(listOf("token-1"), forgotten)
        take()
        assertEquals("Bearer token-2", take().headers["Authorization"])

        repeat(2) { reply(code = 401) }
        assertThrows(IOException::class.java) { runBlocking { drive.read("id1") } }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `every other failure is an exception`() {
        reply(code = 403)
        assertThrows(IOException::class.java) { runBlocking { drive.read("id1") } }
        reply("not JSON")
        assertThrows(IOException::class.java) { runBlocking { drive.list() } }
        reply()
        assertThrows(IOException::class.java) { runBlocking { drive.write(null, "a", "m", ByteArray(1)) } }
        reply(headers = arrayOf("Location" to server.url("/session").toString()))
        reply(code = 500)
        assertThrows(IOException::class.java) { runBlocking { drive.write(null, "a", "m", ByteArray(1)) } }
        reply(code = 404)
        assertThrows(IOException::class.java) { runBlocking { drive.delete("id1") } }
    }
}
