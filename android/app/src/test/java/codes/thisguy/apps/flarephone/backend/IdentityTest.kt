package codes.thisguy.apps.flarephone.backend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class IdentityTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** As after a start of the app. */
    private fun identity() = Identity(File(folder.root, "identity.json"))

    @Test
    fun `everything survives a restart`() {
        val first = identity()
        assertNull(first.token.value)
        first.signedIn("person.1.first")
        first.installationId = "fid-1"

        val second = identity()
        assertEquals(first.deviceId, second.deviceId)
        assertEquals("person.1.first" to "fid-1", second.token.value to second.installationId)
        assertEquals(first.publicKey, second.publicKey)
        // The private half, too.
        val key = second.key(Sealing.keyId(second.publicKey))!!
        assertEquals("text", key.open(Sealing.seal(first.publicKey, "text".toByteArray(), Sealing.ENTRY), Sealing.ENTRY).decodeToString())
        assertNull(second.key("0011223344556677"))
    }

    @Test
    fun `a token has one successor until it has taken over, also after a restart`() {
        assertNull(identity().succession())
        identity().signedIn("person.9.first")
        val (token, next) = identity().succession()!!
        assertEquals("person.9.first", token)
        assertTrue(next, Regex("""person\.10\.[A-Za-z0-9_-]{43}""").matches(next))
        assertEquals(token to next, identity().succession())

        val identity = identity()
        identity.replace(token, next)
        assertEquals(next, identity.token.value)
        val (_, afterNext) = identity.succession()!!
        assertTrue(afterNext.startsWith("person.11."))
    }

    @Test
    fun `a sign-in wins over a renewal that was under way`() {
        val identity = identity()
        identity.signedIn("person.1.first")
        val (token, next) = identity.succession()!!
        identity.signedIn("person.1.second")
        identity.replace(token, next)
        identity.replace(token, null)
        assertEquals("person.1.second", identity.token.value)
        assertNotEquals(next, identity.succession()!!.second)
    }

    @Test
    fun `a text form shows no secrets`() {
        val identity = identity()
        identity.signedIn("person.1.first")
        assertFalse(identity.toString().contains("first"))
    }
}
