package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.data.Attachment.Place
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionRepositoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend()
    private val databases = mutableListOf<AppDatabase>()
    private val running = SupervisorJob()
    private lateinit var identity: Identity
    private var answers = 0
    private var cleared = 0
    private var forgotten = 0

    /** As after a start of the app. */
    private fun repository(): SessionRepository {
        val db = AppDatabase.create(context).also(databases::add)
        identity = Identity(File(context.noBackupFilesDir, "identity.json"))
        val scope = CoroutineScope(SupervisorJob(running) + Dispatchers.Default)
        return DefaultSessionRepository(
            db, backend, identity, scope, integrityToken = { "answer ${++answers} to $it" }, { forgotten++ }, { cleared++ },
        )
    }

    @After
    fun tearDown() {
        // They observe the databases.
        runBlocking { running.cancelAndJoin() }
        databases.forEach { it.close() }
    }

    private val SessionRepository.loggedIn get() = state.value as SessionState.LoggedIn

    private suspend fun SessionRepository.await(condition: (SessionState.LoggedIn) -> Boolean) =
        withTimeout(5_000) { state.first { it is SessionState.LoggedIn && condition(it) } }

    private fun idToken(claims: String) = "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray()) + ".signature"

    private val idToken = idToken("""{"sub":"1","email":"thisguy@example.com","name":"ThisGuy","aud":"x"}""")

    @Test
    fun `login names the device and its key and stores the token and whose data it is`() = runBlocking {
        val repository = repository()
        assertEquals(SessionState.LoggedOut, repository.state.value)
        repository.login(idToken)

        assertEquals(Account("thisguy@example.com", "ThisGuy"), repository.loggedIn.account)
        assertNull(repository.loggedIn.line)
        assertEquals("person.1.first", identity.token.value)
        val request = backend.logins.single()
        assertEquals(listOf(idToken, identity.deviceId, identity.publicKey), listOf(request.idToken, request.deviceId, request.publicKey))
    }

    @Test
    fun `without a name the address stands for it`() = runBlocking {
        val repository = repository()
        repository.login(idToken("""{"sub":"1","email":"thisguy@example.com"}"""))
        assertEquals("thisguy@example.com", repository.loggedIn.account.name)
    }

    @Test
    fun `failed login stays logged out`() {
        val repository = repository()
        backend.loginErrors += FakeBackend.networkError()
        assertThrows(BackendException::class.java) { runBlocking { repository.login(idToken) } }
        assertEquals(SessionState.LoggedOut, repository.state.value)
        assertNull(identity.token.value)
    }

    @Test
    fun `after a lost reply the same user is the same device, and another one is a new device`() = runBlocking {
        val someoneElse = idToken("""{"sub":"2","email":"other@example.com"}""")
        repeat(2) { backend.loginErrors += FakeBackend.networkError() }
        repeat(2) { assertThrows(BackendException::class.java) { runBlocking { repository().login(idToken) } } }
        // The process may also have died between the token and the database.
        identity.signedIn("person.1.first")
        repository().login(someoneElse)

        val (first, again, other) = backend.logins
        assertEquals(first.deviceId to first.publicKey, again.deviceId to again.publicKey)
        assertNotEquals(first.deviceId, other.deviceId)
        assertNotEquals(first.publicKey, other.publicKey)
        assertEquals(other.deviceId to listOf(other.publicKey), identity.deviceId to listOf(identity.publicKey))
    }

    @Test
    fun `another phone is told of only where there is no history yet`() = runBlocking {
        val repository = repository()
        backend.otherDevices = true
        assertTrue(repository.login(idToken))
        identity.replace("person.1.first", null)
        assertFalse(repository.login(idToken))
    }

    @Test
    fun `without another phone nothing is told`() = runBlocking { assertFalse(repository().login(idToken)) }

    @Test
    fun `the challenge is answered, each try with a new answer, three times at most`() = runBlocking {
        fun unavailable() = BackendException(503, "unavailable", "")
        val required = BackendException(403, BackendException.INTEGRITY_REQUIRED, "", challenge = "hash")
        backend.loginErrors += listOf(required, unavailable(), unavailable())
        repository().login(idToken)
        assertEquals(listOf(null, "answer 1 to hash", "answer 2 to hash", "answer 3 to hash"), backend.logins.map { it.integrityToken })

        backend.logins.clear()
        backend.loginErrors += listOf(required, unavailable(), unavailable(), unavailable())
        assertThrows(BackendException::class.java) { runBlocking { repository().login(idToken) } }
        assertEquals(4, backend.logins.size)

        backend.loginErrors.clear()
        backend.loginErrors += listOf(required, BackendException(403, BackendException.INTEGRITY_FAILED, ""))
        val refused = assertThrows(BackendException::class.java) { runBlocking { repository().login(idToken) } }
        assertEquals(BackendException.INTEGRITY_FAILED, refused.code)
    }

    @Test
    fun `account, lines and selected line survive a restart`() = runBlocking {
        val first = repository()
        first.login(idToken)
        val dao = databases.last().stateDao()
        dao.save(dao.get()!!.copy(lines = FakeBackend.LINES))
        first.await { it.line?.id == "line1" }
        first.selectLine("line2")
        first.await { it.line?.id == "line2" }
        assertEquals(false, first.loggedIn.alwaysFlarephone)
        first.setAlwaysFlarephone(true)
        first.await { it.alwaysFlarephone }

        val second = repository()
        assertEquals("ThisGuy", second.loggedIn.account.name)
        assertEquals("line2", second.loggedIn.line?.id)
        assertEquals(false, second.loggedIn.signInAgain)
        assertTrue(second.loggedIn.alwaysFlarephone)
    }

    /** The database as [version] had it. */
    private fun oldDatabase(version: Int, fill: (SQLiteDatabase) -> Unit) {
        val schema = JSONObject(File("schemas/${AppDatabase::class.java.name}/$version.json").readText()).getJSONObject("database")
        val file = context.getDatabasePath("flarephone.db").apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val tables = schema.getJSONArray("entities")
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                db.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                val indices = table.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            fill(db)
            db.version = version
        }
    }

    @Test
    fun `an update from version 4 of the database keeps who is signed in`() {
        oldDatabase(4) {
            it.execSQL(
                "INSERT INTO state (ownerId, email, name, lines, last, confirmed, restored, lastBackup, id) " +
                    "VALUES ('1', 'thisguy@example.com', 'ThisGuy', '[]', 7, 7, 1, 1000, 0)",
            )
        }
        val updated = repository().loggedIn
        assertEquals("thisguy@example.com", updated.account.email)
        assertEquals(false, updated.alwaysFlarephone)
    }

    @Test
    fun `an update from version 5 keeps messages and calls and goes on with the queue`() = runBlocking {
        oldDatabase(5) {
            it.execSQL(
                "INSERT INTO state (ownerId, email, name, lines, selectedLineId, last, confirmed, restored, lastBackup, alwaysFlarephone, id) " +
                    "VALUES ('1', 'thisguy@example.com', 'ThisGuy', '[]', 'line2', 9, 7, 0, 1000, 1, 0)",
            )
            val files = """[{"contentType":"image/png","fileName":"a","place":"IN_BACKUP"},{"contentType":"image/png","fileName":"b","place":"AT_SERVER","entry":8}]"""
            it.execSQL(
                "INSERT INTO messages (id, conversationId, direction, sender, text, attachments, status, sentAt, attempt, read) VALUES " +
                    "('m1', '$THREAD', 'INBOUND', '$REMOTE', 'look', '$files', 'RECEIVED', 10, 1, 'UNREAD'), " +
                    "('m2', '$THREAD', 'OUTBOUND', NULL, 'hello', '[]', 'QUEUED', 20, 1, 'READ')",
            )
            it.execSQL("INSERT INTO calls (callId, lineId, direction, remoteNumber, startedAt) VALUES ('c1', 'line1', 'INBOUND', '$REMOTE', 100)")
            it.execSQL("INSERT INTO call_ends (callId, endedAt, endReason) VALUES ('c1', 120, 'TIMEOUT')")
        }
        assertTrue(repository().loggedIn.alwaysFlarephone)
        val db = databases.last()
        val state = db.stateDao().get()!!
        assertEquals(listOf(9L, 7L, identity.deviceId, "line2"), listOf(state.last, state.confirmed, state.deviceId, state.selectedLineId))
        val (received, queued) = db.messageDao().all()
        assertEquals(listOf(Place.GONE to null, Place.AT_SERVER to 8L), received.attachments.map { it.place to it.entry })
        assertEquals("look" to ReadState.UNREAD, received.text to received.read)
        assertEquals(MessageStatus.QUEUED to 1, queued.status to queued.attempt)
        assertTrue(db.callDao().all().single().missed)
    }

    @Test
    fun `a chosen line that is gone gives way to the first one`() {
        fun state(lines: Int) = SessionState.LoggedIn(Account("", ""), FakeBackend.LINES.take(lines), "line2", signInAgain = false)
        assertEquals(listOf("line2", "line1", null), listOf(2, 1, 0).map { state(it).line?.id })
    }

    @Test
    fun `a refused token keeps the data, for the same user only`() = runBlocking {
        val repository = repository()
        repository.login(idToken)
        identity.replace("person.1.first", null)
        repository.await { it.signInAgain }
        assertTrue(repository().loggedIn.signInAgain)

        val someoneElse = idToken("""{"sub":"2","email":"other@example.com"}""")
        val refused = assertThrows(OtherAccountException::class.java) { runBlocking { repository.login(someoneElse) } }
        assertEquals("thisguy@example.com", refused.email)
        assertEquals(1, backend.logins.size)

        repository.login(idToken("""{"sub":"1","email":"new@example.com","name":"ThisGuy"}"""))
        repository.await { !it.signInAgain && it.account.email == "new@example.com" }
        assertEquals(0, cleared)
    }

    @Test
    fun `logout tells the backend, then erases the app's data, also when the backend cannot be reached`() = runBlocking {
        val repository = repository()
        repository.login(idToken)
        backend.onLogout = {
            // A push or dial request arriving now finds nobody signed in, and the token is still there.
            assertEquals(SessionState.LoggedOut, repository.state.value)
            assertEquals("person.1.first", identity.token.value)
            assertEquals(0, cleared)
            throw FakeBackend.networkError()
        }

        repository.logout()

        assertEquals(1, backend.logouts)
        assertEquals(1, forgotten)
        assertEquals(1, cleared)

        // Something that was under way does not sign the user in again.
        databases.last().stateDao().selectLine("line2")
        Thread.sleep(200)
        assertEquals(SessionState.LoggedOut, repository.state.value)
    }

    @Test
    fun `what is written is on the disk before the backend hears of it`() {
        repository()
        databases.last().openHelper.writableDatabase.run {
            beginTransaction()
            query("PRAGMA synchronous").use {
                it.moveToFirst()
                assertEquals("FULL", listOf("OFF", "NORMAL", "FULL")[it.getInt(0)])
            }
            endTransaction()
        }
    }

    @Test
    fun `the database of an earlier version is replaced`() {
        val file = context.getDatabasePath("flarephone.db").apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE sync_state (cursor TEXT)")
            it.version = 2
        }
        assertEquals(SessionState.LoggedOut, repository().state.value)
    }
}
