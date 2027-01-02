package codes.thisguy.apps.flarephone.data

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteColumn
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.AutoMigrationSpec

/** What only an unlocked phone can read, see [Vault]. The plain databases of [PlainData] have the same tables. */
@Database(
    entities = [CallStart::class, CallEnd::class, MessageRecord::class, ContentKey::class, AppState::class],
    version = 7,
    autoMigrations = [
        AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6, spec = AppDatabase.WithoutBackup::class),
        AutoMigration(from = 6, to = 7),
    ],
)
@TypeConverters(JsonConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun callDao(): CallDao
    abstract fun messageDao(): MessageDao
    abstract fun contentKeyDao(): ContentKeyDao

    /** Only for a plain database. Otherwise it is in the [PhoneDatabase]. */
    abstract fun stateDao(): StateDao

    @DeleteColumn(tableName = "state", columnName = "restored")
    @DeleteColumn(tableName = "state", columnName = "lastBackup")
    class WithoutBackup : AutoMigrationSpec

    companion object {
        const val NAME = "messages.db"
    }
}
