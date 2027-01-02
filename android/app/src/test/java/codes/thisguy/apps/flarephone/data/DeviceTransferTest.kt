package codes.thisguy.apps.flarephone.data

import android.app.Application
import android.content.Context
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.giveCopy
import codes.thisguy.apps.flarephone.setLocked
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.util.ReflectionHelpers

/** Android's own copy from phone to phone, with the files that Android itself finds in our rules. */
@RunWith(RobolectricTestRunner::class)
class DeviceTransferTest {
    @get:Rule
    val luggage = TemporaryFolder()

    private val app: Application = RuntimeEnvironment.getApplication()
    private val idToken = "h." + Base64.getUrlEncoder().withoutPadding()
        .encodeToString("""{"sub":"1","email":"thisguy@example.com","name":"ThisGuy"}""".toByteArray()) + ".s"

    /** The app with the files that are on the phone now, as after a start. */
    private inner class Installation {
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + Dispatchers.Default)
        val identity = identity(app)
        val phone = PhoneDatabase.open(app, TestEncryption)
        private val plain = PlainData(app, phone, identity).also { runBlocking { it.takeState() } }
        val vault: Vault = Vault(app, TestEncryption, identity, plain, scope) { queue.settle() }
        val db get() = runBlocking { vault.db() }
        val backend = FakeBackend({ identity.publicKey }, { identity.contentKey })
        val notifications = RecordingNotifications()
        val session = DefaultSessionRepository(
            phone, vault, backend, identity, scope, integrityToken = { error("not asked for") }, forgetGoogleAccount = {}, eraseAppData = {},
        )
        val queue: QueueStore = QueueStore(app, phone, vault, identity, notifications, FakeContactNames())
        val sync = Sync(app, phone, vault, backend, identity, TokenRenewal(identity, backend), queue, upToDate = {})
        val messages = MessageRepository(app, vault, phone, notifications, scope, requestSync = {})
        val loggedIn get() = session.state.value as SessionState.LoggedIn

        suspend fun message(id: String) = db.messageDao().byIds(listOf(id)).single()

        suspend fun picture(id: String) = message(id).attachments.single().key?.let { key ->
            app.mediaFile(id, 0).takeIf { it.isFile }?.decrypt(key)?.use { it.readBytes() }?.decodeToString()
        }

        suspend fun stop() {
            job.cancelAndJoin()
            db.close()
            phone.close()
        }
    }

    // BackupAnnotations.BackupDestination
    private val cloud = 0
    private val deviceTransfer = 1
    private val crossPlatform = 3

    /** Android's own reading of the rules, which the SDK does not show. */
    private inner class Rules(destination: Int) {
        private val scheme: Any

        init {
            // Robolectric leaves it out.
            ReflectionHelpers.setField(app.applicationInfo, "dataExtractionRulesRes", R.xml.data_extraction_rules)
            scheme = Class.forName("android.app.backup.FullBackup\$BackupScheme")
                .getDeclaredConstructor(Context::class.java, Int::class.java).apply { isAccessible = true }.newInstance(app, destination)
        }

        val included = paths(ReflectionHelpers.callInstanceMethod<Map<String, Set<*>>>(scheme, "maybeParseAndGetCanonicalIncludePaths").values.flatten())
        val excluded = paths(ReflectionHelpers.callInstanceMethod<Set<*>>(scheme, "maybeParseAndGetCanonicalExcludePaths"))

        private fun paths(of: Collection<*>) = of.map { File(ReflectionHelpers.callInstanceMethod<String>(it, "getPath")) }.toSet()

        fun folder(name: String): File = ReflectionHelpers.getField<File>(scheme, name).canonicalFile
    }

    @Test
    fun `nothing goes into the cloud or to an iPhone`() {
        for (destination in listOf(cloud, crossPlatform)) Rules(destination).run {
            assertEquals(emptySet<File>(), included)
            // Android goes through each of these, and leaves out the no-backup and cache folders by itself.
            val own = listOf("ROOT_DIR", "FILES_DIR", "DATABASE_DIR", "SHAREDPREF_DIR")
            assertEquals((own + own.map { "DEVICE_$it" } + "EXTERNAL_DIR").map(::folder).toSet(), excluded)
        }
    }

    private val data = app.dataDir.canonicalFile
    private val copied get() = luggage.root.walk().filter { it.isFile }.map { it.relativeTo(luggage.root).path }.toSet()

    /** What Android does with the old phone, in the running app. */
    private fun copy() {
        luggage.root.listFiles()!!.forEach { it.deleteRecursively() }
        giveCopy(app, TestEncryption) {
            Rules(deviceTransfer).run {
                assertEquals(emptySet<File>(), excluded)
                // Robolectric has another folder for the same.
                included.map { it.relativeTo(folder("ROOT_DIR")).path }.filter { File(data, it).exists() }
                    .forEach { File(data, it).copyRecursively(File(luggage.root, it)) }
            }
        }
        assertFalse(app.getDatabasePath(PlainData.COPY).exists())
    }

    /** And with the new one. */
    private fun setUpNewPhone() {
        data.listFiles()!!.forEach { folder -> folder.listFiles().orEmpty().forEach { it.deleteRecursively() } }
        TestEncryption.deleteKeys()
        luggage.root.copyRecursively(data)
    }

    @Test
    fun `a new phone starts with the messages, asks for the sign-in and goes on with its own queue`() = runBlocking {
        val old = Installation()
        old.session.login(idToken)
        suspend fun receive(id: String, files: Int = 0) =
            old.backend.put(QueueItem.NewMessage(inbound(id, files = files))).also { assertTrue(old.queue.accept(it)) }
        old.queue.accept(old.backend.put(QueueItem.Lines(FakeBackend.LINES)))
        old.backend.putFile(receive("picture", files = 1), 0, "picture")
        assertTrue(old.sync.run())
        receive("waiting", files = 1)
        old.messages.markRead(THREAD)
        receive("unread")
        old.queue.accept(old.backend.put(started("c1")))
        old.queue.accept(old.backend.put(ended("c1")))
        old.messages.send(THREAD, "to be sent", emptyList())
        old.messages.send(OTHER, "too old", emptyList())
        // A code was on its screen.
        old.phone.stateDao().expectHistory()
        old.phone.stateDao().selectLine("line2")
        old.phone.stateDao().setAlwaysFlarephone(true)
        // Half a copy is no copy.
        setLocked(true)
        receive("while locked")
        copy()
        assertEquals(emptySet<String>(), copied)
        // The backend has deleted it already, and the app has not been opened since.
        setLocked(false)
        assertEquals(1, old.phone.waitingDao().all().count { it.item is QueueItem.NewMessage })
        repeat(2) { copy() }
        assertEquals(setOf("databases/copy.db", "files/media/picture.0"), copied)
        // The app goes on with its notification.
        old.queue.settle()
        assertEquals(listOf("while locked"), old.notifications.filledIn)
        val before = old.db.messageDao().all()
        val picture = old.picture("picture")
        old.stop()
        setUpNewPhone()

        val new = Installation()
        assertNotEquals(old.identity.deviceId, new.identity.deviceId)
        assertTrue(new.loggedIn.signInAgain)
        assertEquals("line2" to false, new.loggedIn.line?.id to new.loggedIn.alwaysFlarephone)
        assertEquals(before.map { it.id to it.text }, new.db.messageDao().all().map { it.id to it.text })
        assertEquals("picture", picture)
        assertEquals(listOf("picture", null), listOf("picture", "waiting").map { new.picture(it) })
        assertFalse(app.getDatabasePath("flarephone.db").exists())
        assertEquals(listOf(ReadState.READ_HERE, ReadState.UNREAD), listOf("waiting", "unread").map { new.message(it).read })
        assertTrue(new.db.callDao().all().single().missed)

        // The sign-in comes a month after the first start.
        new.phone.outboxDao().all().single { it.text == "too old" }
            .let { new.phone.outboxDao().put(it.copy(sentAt = it.sentAt - TimeUnit.DAYS.toMillis(31))) }

        // The other phone is signed in, but its history is already here.
        new.backend.otherDevices = true
        assertFalse(new.session.login(idToken))
        new.backend.put(QueueItem.NewMessage(inbound("news")))
        assertTrue(new.sync.run())
        assertEquals(0L, new.backend.reads.first().after)
        assertEquals(new.identity.deviceId, new.backend.logins.single().deviceId)
        assertEquals(listOf("news"), new.notifications.shown.map { it.text })
        assertTrue(new.notifications.notices.isEmpty())
        assertEquals(setOf("picture", "waiting"), new.backend.readMarks.single().toSet())

        // The backend knows the id, should the other phone send it as well.
        val queued = before.single { it.text == "to be sent" }
        assertEquals(listOf(queued.id to 1), new.backend.sendCalls.map { (id, request) -> id to request.attempt })
        assertEquals(MessageStatus.SENT, new.message(queued.id).status)
        val tooOld = before.single { it.text == "too old" }
        assertEquals(MessageStatus.FAILED to 0, new.message(tooOld.id).let { it.status to it.attempt })
        // The other phone has sent it after all.
        new.queue.accept(new.backend.put(QueueItem.NewMessage(outbound(tooOld.id, MessageStatus.SENT, attempt = 1))))
        assertEquals(MessageStatus.SENT to 1, new.message(tooOld.id).let { it.status to it.attempt })
        assertTrue(new.sync.run())
        new.stop()

        // Only the first start forgets anything. A copy that this phone began to give away is none that it has got.
        app.getDatabasePath(PlainData.COPY).writeText("left")
        val last = Installation()
        withTimeout(5_000) { last.session.state.first { it is SessionState.LoggedIn && !it.signInAgain } }
        last.phone.stateDao().get()!!.let { assertTrue(it.last > 0 && it.last == it.confirmed) }
        assertFalse(app.getDatabasePath(PlainData.COPY).exists())
        last.stop()
    }
    /** The app was updated, but not opened since; or the old phone has an earlier version. */
    @Test
    fun `what is not encrypted yet goes as it is, and nothing is made where nobody has signed in`() {
        copy()
        assertEquals(emptySet<String>(), copied)
        assertEquals(emptyList<File>(), app.noBackupFilesDir.listFiles()!!.toList())

        app.getDatabasePath("flarephone.db").apply { parentFile!!.mkdirs() }.writeText("plain")
        File(app.filesDir, "messages").mkdirs()
        File(app.filesDir, "messages/m1.0").writeText("picture")
        setLocked(true)
        copy()
        assertEquals(setOf("databases/flarephone.db", "files/messages/m1.0"), copied)
    }
}
