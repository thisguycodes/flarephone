package codes.thisguy.apps.flarephone.data

import android.app.Application
import android.content.Context
import codes.thisguy.apps.flarephone.R
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.TokenRenewal
import codes.thisguy.apps.flarephone.data.Attachment.Place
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
        val db = AppDatabase.create(app)
        val identity = Identity(File(app.noBackupFilesDir, "identity.json"))
        val backend = FakeBackend { identity.publicKey }
        val notifications = RecordingNotifications()
        val session = DefaultSessionRepository(
            db, backend, identity, scope, integrityToken = { error("not asked for") }, forgetGoogleAccount = {}, eraseAppData = {},
        )
        val queue = QueueStore(db, identity, notifications, FakeContactNames())
        val sync = Sync(app, db, backend, identity, TokenRenewal(identity, backend), queue, upToDate = {})
        val messages = messages(System::currentTimeMillis)
        val loggedIn get() = session.state.value as SessionState.LoggedIn

        fun messages(clock: () -> Long) = MessageRepository(app, db, notifications, scope, requestSync = {}, clock)

        suspend fun message(id: String) = db.messageDao().byIds(listOf(id)).single()

        suspend fun stop() {
            job.cancelAndJoin()
            db.close()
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

    /** What Android does when it sets up the new phone. */
    private fun moveToNewPhone() {
        val data = app.dataDir.canonicalFile
        Rules(deviceTransfer).run {
            assertEquals(emptySet<File>(), excluded)
            // Robolectric has another folder for the same.
            included.map { it.relativeTo(folder("ROOT_DIR")).path }.filter { File(data, it).exists() }
                .forEach { File(data, it).copyRecursively(File(luggage.root, it)) }
        }
        data.listFiles()!!.forEach { folder -> folder.listFiles().orEmpty().forEach { it.deleteRecursively() } }
        luggage.root.copyRecursively(data)
        val files = data.walk().filter { it.isFile }.map { it.relativeTo(data).path }.toSet()
        assertEquals(setOf("databases/flarephone.db", "databases/flarephone.db-wal", "files/messages/picture.0"), files)
    }

    @Test
    fun `a new phone starts with the messages, asks for the sign-in and goes on with its own queue`() = runBlocking {
        val old = Installation()
        old.session.login(idToken)
        suspend fun receive(id: String, vararg media: MediaRef) =
            old.backend.put(QueueItem.NewMessage(inbound(id, id, *media))).also { assertTrue(old.queue.accept(it)) }
        old.queue.accept(old.backend.put(QueueItem.Lines(FakeBackend.LINES)))
        old.backend.putFile(receive("picture", MediaRef("image/png")), 0, "picture/0", "picture")
        assertTrue(old.sync.run())
        receive("waiting", MediaRef("image/png"))
        old.messages.markRead(THREAD)
        receive("unread")
        old.queue.accept(old.backend.put(started("c1")))
        old.queue.accept(old.backend.put(ended("c1")))
        old.messages.send(THREAD, "to be sent", emptyList())
        old.messages.send(THREAD, "too old", emptyList())
        // A code was on its screen.
        old.db.stateDao().expectHistory()
        old.db.stateDao().selectLine("line2")
        old.db.stateDao().setAlwaysFlarephone(true)
        val before = old.db.messageDao().all()
        // Copied as it is when Android ends the process: the newest changes are only in the -wal file.
        moveToNewPhone()
        old.stop()

        val new = Installation()
        assertNotEquals(old.identity.deviceId, new.identity.deviceId)
        assertTrue(new.loggedIn.signInAgain)
        assertEquals("line2" to false, new.loggedIn.line?.id to new.loggedIn.alwaysFlarephone)
        assertEquals(before.map { it.id to it.text }, new.db.messageDao().all().map { it.id to it.text })
        assertEquals("picture", app.messageFile("picture", 0).readText())
        assertEquals(listOf(Place.HERE, Place.GONE), listOf("picture", "waiting").map { new.message(it).attachments.single().place })
        assertEquals(listOf(ReadState.READ_HERE, ReadState.UNREAD), listOf("waiting", "unread").map { new.message(it).read })
        assertTrue(new.db.callDao().all().single().missed)

        // The sign-in comes a month after the first start.
        new.message(before.single { it.text == "too old" }.id)
            .let { new.db.messageDao().upsert(it.copy(sentAt = it.sentAt - TimeUnit.DAYS.toMillis(31))) }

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

        // Only the first start forgets anything.
        val last = Installation()
        withTimeout(5_000) { last.session.state.first { it is SessionState.LoggedIn && !it.signInAgain } }
        last.db.stateDao().get()!!.let { assertTrue(it.last > 0 && it.last == it.confirmed) }
        last.stop()
    }
}
