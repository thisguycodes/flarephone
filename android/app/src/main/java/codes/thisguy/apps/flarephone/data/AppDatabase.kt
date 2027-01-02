package codes.thisguy.apps.flarephone.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [CallStart::class, CallEnd::class, MessageRecord::class, AppState::class],
    version = 5,
    autoMigrations = [AutoMigration(from = 4, to = 5)],
)
@TypeConverters(JsonConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun callDao(): CallDao
    abstract fun messageDao(): MessageDao
    abstract fun stateDao(): StateDao

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "flarephone.db")
                // They only ever held the data of the mock backend.
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2, 3)
                .build()
    }
}
