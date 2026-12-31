package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [CallRecord::class, MessageRecord::class, SyncState::class],
    version = 2,
    exportSchema = false,
)
@TypeConverters(AttachmentsConverter::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun callDao(): CallDao
    abstract fun messageDao(): MessageDao
    abstract fun syncStateDao(): SyncStateDao

    companion object {
        /**
         * A new version starts empty: the server gives back everything but texts that were not sent
         * yet, what has been read, and "call back" from the system call log for earlier calls.
         */
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "flarephone.db")
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
