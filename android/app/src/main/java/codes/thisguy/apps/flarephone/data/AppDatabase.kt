package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteColumn
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.AutoMigrationSpec
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import codes.thisguy.apps.flarephone.data.Attachment.Place

@Database(
    entities = [CallStart::class, CallEnd::class, MessageRecord::class, AppState::class],
    version = 6,
    autoMigrations = [AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6, spec = AppDatabase.WithoutBackup::class)],
)
@TypeConverters(JsonConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun callDao(): CallDao
    abstract fun messageDao(): MessageDao
    abstract fun stateDao(): StateDao

    /**
     * To be called before anything else uses the data. If Android has copied it from another phone, forgets what counts
     * only there. [deviceId] is that of this installation.
     */
    suspend fun settle(deviceId: String) = withTransaction {
        val state = stateDao().get()
        if (state == null || state.deviceId == deviceId) return@withTransaction
        // An update from version 5, which was never copied.
        if (state.deviceId == null) return@withTransaction stateDao().save(state.copy(deviceId = deviceId))

        // They wait in the queue of the other phone, which this one cannot read.
        for (message in messageDao().withFiles(Place.AT_SERVER.name)) {
            val attachments = message.attachments.map { if (it.place == Place.AT_SERVER) it.copy(place = Place.GONE, entry = null) else it }
            messageDao().upsert(message.copy(attachments = attachments))
        }
        stateDao().save(state.copy(deviceId = deviceId, last = 0, confirmed = 0, alwaysFlarephone = false, historyExpected = false))
    }

    @DeleteColumn(tableName = "state", columnName = "restored")
    @DeleteColumn(tableName = "state", columnName = "lastBackup")
    class WithoutBackup : AutoMigrationSpec {
        /** Nobody fetches the pictures any more that were only in the backup. */
        override fun onPostMigrate(db: SupportSQLiteDatabase) =
            db.execSQL("UPDATE messages SET attachments = replace(attachments, '\"place\":\"IN_BACKUP\"', '\"place\":\"GONE\"')")
    }

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "flarephone.db")
                // They only ever held the data of the mock backend.
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2, 3)
                .addCallback(object : Callback() {
                    // Android's default can lose the last changes when the power fails, and by then the backend has deleted its copy.
                    override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA synchronous = FULL")
                })
                .build()
    }
}
