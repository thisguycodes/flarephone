package codes.thisguy.apps.flarephone.backend

import android.content.ContentValues
import android.provider.MediaStore
import androidx.room.Room
import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.History
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.QueueStore

/** mock flavor: a second phone of the user that has one more conversation. Its file is encrypted like a real one. */
object OtherPhone {
    /** Puts the file for [code] into Downloads, where Quick Share would put it. */
    suspend fun send(container: AppContainer, code: PairingCode) {
        val app = container.app
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        db.stateDao().save(checkNotNull(container.db.stateDao().get()))
        SeedHistory.otherPhone().forEach { db.messageDao().upsert(it) }
        val file = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, History.FILE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
        }
        val uri = checkNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, file))
        checkNotNull(app.contentResolver.openOutputStream(uri)).buffered().use {
            val queue = QueueStore(db, container.identity, container.notifications, container.contactNames)
            History(app, db, container.backend, container.identity, container.sync, queue, requestSync = {})
                .write(it, container.identity.publicKey, code, progress = {})
        }
        db.close()
    }
}
