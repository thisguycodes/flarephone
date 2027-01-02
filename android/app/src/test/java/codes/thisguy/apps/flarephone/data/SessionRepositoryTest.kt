package codes.thisguy.apps.flarephone.data

import android.content.Context
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.Identity
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    private val databases = mutableListOf<PhoneDatabase>()
    private val running = SupervisorJob()
    private lateinit var identity: Identity
    private var answers = 0
    private var cleared = 0
    private var forgotten = 0

    /** As after a start of the app. */
    private fun repository(): SessionRepository {
        val phone = PhoneDatabase.open(context, TestEncryption).also(databases::add)
        identity = identity(context)
        val scope = CoroutineScope(SupervisorJob(running) + Dispatchers.Default)
        val vault = Vault(context, TestEncryption, identity, PlainData(context, phone, identity), scope) {}
        return DefaultSessionRepository(
            phone, vault, backend, identity, scope, integrityToken = { "answer ${++answers} to $it" }, { forgotten++ }, { cleared++ },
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
        assertEquals(
            listOf(idToken, identity.deviceId, identity.publicKey, identity.contentKey),
            listOf(request.idToken, request.deviceId, request.publicKey, request.contentKey),
        )
        assertNotEquals(identity.publicKey, identity.contentKey)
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
}
