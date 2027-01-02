package codes.thisguy.apps.flarephone.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.setLocked
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An update from a version whose database and pictures were not encrypted. */
@RunWith(RobolectricTestRunner::class)
class PlainDataTest {
    private val name = "updated"
    private val context = phoneContext(name)
    private val file = context.getDatabasePath("flarephone.db")
    private val phones = mutableListOf<TestPhone>()

    /** As after a start of the app. */
    private fun start() = TestPhone(name = name, signIn = false).also(phones::add)

    private fun TestPhone.stop() {
        close()
        phones -= this
    }

    @After
    fun tearDown() = phones.forEach { it.close() }

    /** The database as [version] had it. */
    private fun oldDatabase(version: Int, fill: (SQLiteDatabase) -> Unit) {
        val schema = JSONObject(File("schemas/${AppDatabase::class.java.name}/$version.json").readText()).getJSONObject("database")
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

    private fun plainPicture(name: String) = File(context.filesDir, "messages/$name").apply { parentFile!!.mkdirs() }

    /** Of the version before this one: 250 messages, one with a picture, one still to be sent, and a call. */
    private fun fillVersion6() {
        oldDatabase(6) {
            it.execSQL(
                "INSERT INTO state (ownerId, email, name, lines, selectedLineId, last, confirmed, deviceId, alwaysFlarephone, historyExpected, id) " +
                    "VALUES ('1', 'thisguy@example.com', 'ThisGuy', '[]', 'line2', 9, 7, NULL, 1, 0, 0)",
            )
            for (i in 100 until 350) it.execSQL(
                "INSERT INTO messages (id, conversationId, direction, sender, text, attachments, status, sentAt, attempt, read) VALUES " +
                    "('m$i', '$THREAD', 'INBOUND', '$REMOTE', 'text $i', '[]', 'RECEIVED', $i, 1, 'READ')",
            )
            it.execSQL("UPDATE messages SET attachments = '[{\"contentType\":\"image/png\",\"fileName\":\"a.png\",\"place\":\"HERE\"}]' WHERE id = 'm100'")
            it.execSQL("UPDATE messages SET status = 'QUEUED', direction = 'OUTBOUND', sentAt = ${System.currentTimeMillis()} WHERE id = 'm349'")
            it.execSQL("INSERT INTO calls (callId, telecomId, lineId, direction, remoteNumber, startedAt) VALUES ('c1', 't1', 'line1', 'INBOUND', '$REMOTE', 100)")
            it.execSQL("INSERT INTO call_ends (callId, endedAt, endReason) VALUES ('c1', 120, 'TIMEOUT')")
        }
        plainPicture("m100.0").writeText("picture")
        plainPicture("of no message.0").writeText("picture")
    }

    /** What the phone has in the end. */
    private suspend fun TestPhone.hasEverything() {
        withTimeout(10_000) { vault.observe { it.messageDao().observeConversations() }.first() }
        assertEquals((100 until 350).map { "text $it" }.toSet(), db.messageDao().all().map { it.text }.toSet())
        assertEquals("picture", picture("m100"))
        assertEquals(listOf("m349"), phone.outboxDao().all().map { it.messageId })
        assertEquals("c1", db.callDao().byTelecomId("t1")?.callId)
        assertTrue(db.callDao().all().single().missed)
        assertFalse(file.exists())
        assertFalse(plainPicture("m100.0").parentFile!!.list()!!.any())
    }

    @Test
    fun `an update on a locked phone goes on with the queue, and takes over the messages once it is unlocked`() = runBlocking {
        fillVersion6()
        setLocked(true)
        val updated = start()
        val state = updated.state()
        assertEquals(listOf(9L, 7L, updated.identity.deviceId, "line2"), listOf(state.last, state.confirmed, state.deviceId, state.selectedLineId))
        updated.identity.signedIn("person.1.first")
        // It rings, announces and confirms as before. Without a content key the backend seals in one part.
        assertNull(updated.identity.contentKey)
        val entries = listOf(QueueItem.NewMessage(inbound("new")), started("c2")).map(updated.backend::put)
        updated.queue.store(entries, after = 9)
        updated.push(entries.last())
        assertEquals(listOf(started("c2") to "ThisGuy"), updated.rung)
        assertEquals(listOf<String?>(null), updated.notifications.shown.map { it.text })
        assertTrue(updated.sync.run())
        assertEquals(updated.last(), updated.state().confirmed)
        assertTrue(file.exists())

        updated.unlock()
        withTimeout(10_000) { while (updated.phone.waitingDao().all().any { it.callId == null }) delay(10) }
        assertEquals("new", updated.db.messageDao().byIds(listOf("new")).single().text)
        assertEquals(listOf("new"), updated.notifications.filledIn)
        assertEquals(252, updated.db.messageDao().count() + updated.db.callDao().all().size - 1)
        // Only now it has a key for what an unlocked phone can read.
        assertTrue(updated.sync.run())
        assertEquals(updated.identity.contentKey, updated.backend.reads.last().contentKey)
        assertEquals(listOf("m349"), updated.backend.sendCalls.map { it.first })
    }

    @Test
    fun `it goes on where it was broken off`() = runBlocking {
        fillVersion6()
        val old = file.readBytes()
        setLocked(true)
        // After the first hundred messages, then after the last one.
        for (broken in listOf("messages WHEN NEW.id = 'm250'", "calls")) {
            val phone = start()
            setLocked(false)
            val db = openMessages(phone.context, TestEncryption)!!
            val sql = db.openHelper.writableDatabase
            val (table, condition) = broken.split(" ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            sql.execSQL("CREATE TRIGGER broken BEFORE INSERT ON $table $condition BEGIN SELECT RAISE(ABORT, 'broken'); END")
            val failure = runCatching { PlainData(phone.context, phone.phone, phone.identity).moveTo(db) }.exceptionOrNull()
            assertTrue("$failure", failure is SQLiteException)
            assertEquals(if (table == "messages") 100 else 250, db.messageDao().count())
            assertFalse(plainPicture("m100.0").exists())
            assertTrue(file.exists())
            sql.execSQL("DROP TRIGGER broken")
            db.close()
            setLocked(true)
            phone.stop()
        }
        setLocked(false)
        val phone = start()
        phone.hasEverything()
        phone.stop()

        // The messages were stored, but not yet deleted in the old place: the picture keeps the key that is stored with it.
        file.writeBytes(old)
        plainPicture("m100.0").writeText("picture")
        start().hasEverything()
    }

    @Test
    fun `the screens wait until everything is there`() = runBlocking {
        fillVersion6()
        val phone = start()
        assertEquals(1, withTimeout(10_000) { phone.messages.conversations.first() }.size)
        phone.hasEverything()
        phone.stop()
        // Once.
        start().hasEverything()
    }

    @Test
    fun `an update from version 4 of the database keeps who is signed in`() = runBlocking {
        oldDatabase(4) {
            it.execSQL(
                "INSERT INTO state (ownerId, email, name, lines, last, confirmed, restored, lastBackup, id) " +
                    "VALUES ('1', 'thisguy@example.com', 'ThisGuy', '[]', 7, 7, 1, 1000, 0)",
            )
        }
        val state = start().state()
        assertEquals("thisguy@example.com", state.email)
        assertEquals(false, state.alwaysFlarephone)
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
        val phone = start()
        val state = phone.state()
        assertEquals(listOf(9L, 7L, phone.identity.deviceId, "line2"), listOf(state.last, state.confirmed, state.deviceId, state.selectedLineId))
        assertTrue(state.alwaysFlarephone)
        val (received, queued) = phone.db.messageDao().all()
        // The pictures were never here.
        assertEquals(listOf("a", "b"), received.attachments.map { it.fileName })
        assertEquals(listOf(null, null), List(2) { phone.picture("m1", it) })
        assertEquals("look" to ReadState.UNREAD, received.text to received.read)
        assertEquals(MessageStatus.QUEUED to 1, queued.status to queued.attempt)
        assertTrue(phone.db.callDao().all().single().missed)
    }

    @Test
    fun `the database of a much earlier version is replaced`() = runBlocking {
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE sync_state (cursor TEXT)")
            it.version = 2
        }
        val phone = start()
        assertNull(phone.phone.stateDao().get())
        assertEquals(0, phone.db.messageDao().count())
        assertFalse(file.exists())
    }
}
