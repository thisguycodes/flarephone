package codes.thisguy.apps.flarephone.backend

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderDriveTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a file is written, replaced by its id and deleted`() = runBlocking {
        val drive = FolderDrive(folder.root.resolve("drive")) { it.write(null, "seed", "s", ByteArray(1)) }
        assertEquals(listOf("seed" to "s"), drive.list().map { it.name to it.mac })
        val id = drive.write(null, "a", "", "one".toByteArray())
        assertEquals(id, drive.list().single { it.name == "a" }.id)
        assertEquals(id, drive.write(id, "a", "", "two".toByteArray()))
        assertEquals("two", drive.read(id).decodeToString())

        drive.delete(id)
        assertThrows(IOException::class.java) { runBlocking { drive.read(id) } }
        assertTrue(drive.list().none { it.name == "a" })
    }
}
