package codes.thisguy.apps.flarephone.backend

import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import androidx.room.Room
import codes.thisguy.apps.flarephone.AppContainer
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.History
import codes.thisguy.apps.flarephone.data.PairingCode
import codes.thisguy.apps.flarephone.data.writeHistory

/** mock flavor: a second phone of the user that has one more conversation. Its file is encrypted like a real one. */
object OtherPhone {
    /** Puts the file for [code] where Quick Share would put it. */
    suspend fun send(container: AppContainer, code: PairingCode) {
        val app = container.app
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        SeedHistory.otherPhone().forEach { db.messageDao().upsert(it) }
        val file = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, History.FILE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Quick Share")
        }
        val uri = checkNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, file))
        checkNotNull(app.contentResolver.openOutputStream(uri)).buffered().use {
            app.writeHistory(db, GoogleAccount.ID, it, checkNotNull(container.identity.contentKey), code, progress = {})
        }
        db.close()
    }
}
